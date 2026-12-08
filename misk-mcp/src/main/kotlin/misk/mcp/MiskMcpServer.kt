@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.google.inject.Provider
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.logging.getLogger
import misk.mcp.config.McpServerConfig
import misk.mcp.config.asIcon
import misk.mcp.internal.McpDispatcher
import misk.mcp.internal.McpExtension
import misk.mcp.internal.McpMethodHandler
import misk.mcp.internal.McpToolAuthorizers
import misk.mcp.internal.RequestStateCodec
import misk.mcp.internal.UriTemplate
import misk.mcp.protocol.EmptyJsonObject
import misk.mcp.protocol.Implementation
import misk.mcp.protocol.Prompt
import misk.mcp.protocol.PromptReference
import misk.mcp.protocol.Reference
import misk.mcp.protocol.Resource
import misk.mcp.protocol.ResourceTemplate
import misk.mcp.protocol.ResourceTemplateReference
import misk.mcp.protocol.ServerCapabilities
import misk.mcp.protocol.Tool
import misk.mcp.protocol.ToolAnnotations
import misk.scope.ActionScoped

/**
 * Misk's Model Context Protocol (MCP) server.
 *
 * The server serves the registered [McpTool], [McpResource], [McpResourceTemplate] and [McpPrompt] implementations to
 * MCP clients over Streamable HTTP. It speaks both protocol eras:
 * - **Modern** (2026-07-28): stateless requests that carry the protocol version and client capabilities in `_meta`.
 *   Clients learn about the server with `server/discover`.
 * - **Legacy** (2025-11-25 and earlier): clients open with `initialize`. The server keeps no state between requests.
 *
 * Each handler runs inline on the web action's coroutine, so `ActionScoped` values and coroutine context elements that
 * the web action installs are visible to it.
 *
 * [McpServerModule] creates the server, and web actions use it through [misk.mcp.action.McpStreamManager]:
 * ```kotlin
 * class MyMcpWebAction @Inject constructor(
 *   private val mcpStreamManager: McpStreamManager
 * ) : WebAction {
 *
 *   @McpPost
 *   suspend fun handleMcpRequest(
 *     @RequestBody message: JSONRPCMessage,
 *     sendChannel: SendChannel<ServerSentEvent>
 *   ) {
 *     mcpStreamManager.withSseChannel(sendChannel) { handleMessage(message) }
 *   }
 * }
 * ```
 *
 * The server advertises the tools, resources and prompts capabilities when at least one of each kind is registered.
 * `tools/list` and `prompts/list` return their items sorted by name, and `resources/list` and
 * `resources/templates/list` sorted by URI and URI template, whatever the order they were registered in. Every tool
 * call records [McpMetrics.mcpToolHandlerLatency]. [McpToolAuthorizer]s can restrict who may call each tool.
 *
 * @see misk.mcp.action.McpStreamManager For handling requests in web actions
 */
@ExperimentalMiskApi
class MiskMcpServer
internal constructor(
  val name: String,
  val version: String,
  val config: McpServerConfig,
  tools: Set<McpTool<*>>,
  resources: Set<McpResource>,
  resourceTemplates: Set<McpResourceTemplate>,
  prompts: Set<McpPrompt>,
  completionProviders: Set<McpCompletionProvider>,
  private val instructionsProvider: Provider<String>? = null,
  internal val mcpMetrics: McpMetrics,
  private val caller: ActionScoped<MiskCaller?>,
  private val toolAuthorizers: McpToolAuthorizers = McpToolAuthorizers.NONE,
  internal val requestStateCodec: RequestStateCodec? = null,
  extensions: Set<McpExtension> = emptySet(),
) {
  val serverInfo: Implementation =
    Implementation(
      name = name,
      version = version,
      title = config.title,
      websiteUrl = config.website_url,
      icons = config.icons.map { it.asIcon() }.ifEmpty { null },
    )

  val capabilities: ServerCapabilities =
    ServerCapabilities(
      tools = if (tools.isNotEmpty()) ServerCapabilities.Tools() else null,
      resources =
        if (resources.isNotEmpty() || resourceTemplates.isNotEmpty()) ServerCapabilities.Resources() else null,
      prompts = if (prompts.isNotEmpty()) ServerCapabilities.Prompts() else null,
      completions = if (completionProviders.isNotEmpty()) EmptyJsonObject else null,
      extensions = extensions.associate { it.id to it.settings }.ifEmpty { null },
    )

  /** What `initialize` declares. Extensions are part of MCP 2026-07-28, so legacy clients don't see them. */
  internal val legacyCapabilities: ServerCapabilities = capabilities.copy(extensions = null)

  val instructions: String?
    get() = instructionsProvider?.get()

  internal val tools: Map<String, RegisteredTool> =
    tools.sortedBy { it.name }.associate { it.name to RegisteredTool(it, it.toTool()) }

  internal val resources: Map<String, RegisteredResource> =
    resources.sortedBy { it.uri }.associate { it.uri to RegisteredResource(it, it.toResource()) }

  internal val resourceTemplates: List<RegisteredResourceTemplate> =
    resourceTemplates
      .sortedBy { it.uriTemplate }
      .map { RegisteredResourceTemplate(it, it.toResourceTemplate(), UriTemplate(it.uriTemplate)) }

  internal val prompts: Map<String, RegisteredPrompt> =
    prompts.sortedBy { it.name }.associate { it.name to RegisteredPrompt(it, it.toPrompt()) }

  internal val completionProviders: Map<String, McpCompletionProvider> =
    completionProviders.associateBy { provider ->
      val ref = provider.ref
      val registered =
        when (ref) {
          is PromptReference -> ref.name in this.prompts
          is ResourceTemplateReference -> this.resourceTemplates.any { it.definition.uriTemplate == ref.uri }
        }
      require(registered) { "${provider::class.simpleName} completes ${ref.key}, which server $name doesn't serve" }
      ref.key
    }

  internal val extensionMethods: Map<String, McpMethodHandler> =
    extensions.flatMap { it.methods.entries }.associate { it.key to it.value }

  init {
    require(this.completionProviders.size == completionProviders.size) {
      "Server $name has more than one completion provider for the same prompt or resource template"
    }
    require(capabilities.extensions.orEmpty().size == extensions.size) {
      "Server $name has more than one extension with the same id"
    }
    require(extensionMethods.size == extensions.sumOf { it.methods.size }) {
      "Server $name has more than one extension serving the same method"
    }
    val shadowed = extensionMethods.keys intersect McpDispatcher.CORE_METHODS
    require(shadowed.isEmpty()) { "Server $name has extensions that serve core methods: ${shadowed.joinToString()}" }
  }

  internal val dispatcher = McpDispatcher(this)

  internal class RegisteredTool(val handler: McpTool<*>, val definition: Tool)

  internal class RegisteredResource(val handler: McpResource, val definition: Resource)

  internal class RegisteredResourceTemplate(
    val handler: McpResourceTemplate,
    val definition: ResourceTemplate,
    val uriTemplate: UriTemplate,
  )

  internal class RegisteredPrompt(val handler: McpPrompt, val definition: Prompt)

  /**
   * Whether the caller may call [toolName]: every [McpToolAuthorizer] for the tool must allow them. Requests run in the
   * web action's scope, so this reads its caller, and only for tools that an authorizer restricts.
   */
  internal fun authorized(toolName: String): Boolean {
    val authorizers = toolAuthorizers.forTool(toolName)
    if (authorizers.isEmpty()) return true
    val caller = caller.getIfInScope()
    if (authorizers.all { it.authorize(caller) == McpToolAuthorizer.Decision.ALLOW }) return true
    logger.warn { "${caller ?: "Unauthenticated caller"} is not allowed to call MCP tool '$toolName'" }
    return false
  }

  private companion object {
    val logger = getLogger<MiskMcpServer>()
  }
}

private fun McpTool<*>.toTool() =
  Tool(
    name = name,
    title = title,
    icons = icons.ifEmpty { null },
    inputSchema = inputSchema,
    description = description,
    outputSchema = outputSchema,
    annotations =
      ToolAnnotations(
        title = title,
        readOnlyHint = readOnlyHint,
        destructiveHint = destructiveHint,
        idempotentHint = idempotentHint,
        openWorldHint = openWorldHint,
      ),
    meta = meta,
  )

private fun McpResource.toResource() =
  Resource(
    uri = uri,
    name = name,
    title = title,
    icons = icons.ifEmpty { null },
    description = description,
    mimeType = mimeType,
    meta = meta,
  )

private fun McpResourceTemplate.toResourceTemplate() =
  ResourceTemplate(
    uriTemplate = uriTemplate,
    name = name,
    title = title,
    icons = icons.ifEmpty { null },
    description = description,
    mimeType = mimeType,
    meta = meta,
  )

private fun McpPrompt.toPrompt() =
  Prompt(name = name, title = title, icons = icons.ifEmpty { null }, description = description, arguments = arguments)

/** Identifies a prompt or resource template for completion. */
internal val Reference.key: String
  get() =
    when (this) {
      is PromptReference -> "$type:$name"
      is ResourceTemplateReference -> "$type:$uri"
    }
