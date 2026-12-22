package misk.mcp.internal

import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.util.Base64
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import misk.annotation.ExperimentalMiskApi
import misk.logging.getLogger
import misk.mcp.McpJson
import misk.mcp.McpMetrics
import misk.mcp.MiskMcpServer
import misk.mcp.key
import misk.mcp.protocol.CacheScope
import misk.mcp.protocol.CallToolRequest
import misk.mcp.protocol.CallToolRequestParams
import misk.mcp.protocol.CallToolResult
import misk.mcp.protocol.CompleteRequest
import misk.mcp.protocol.CompleteRequestParams
import misk.mcp.protocol.CompleteResult
import misk.mcp.protocol.DEFAULT_NEGOTIATED_PROTOCOL_VERSION
import misk.mcp.protocol.DiscoverResult
import misk.mcp.protocol.EmptyJsonObject
import misk.mcp.protocol.GetPromptRequest
import misk.mcp.protocol.GetPromptRequestParams
import misk.mcp.protocol.GetPromptResult
import misk.mcp.protocol.Implementation
import misk.mcp.protocol.InitializeRequestParams
import misk.mcp.protocol.InitializeResult
import misk.mcp.protocol.InputRequiredResult
import misk.mcp.protocol.JSONRPCError
import misk.mcp.protocol.JSONRPCMessage
import misk.mcp.protocol.JSONRPCRequest
import misk.mcp.protocol.JSONRPCResponse
import misk.mcp.protocol.LATEST_LEGACY_PROTOCOL_VERSION
import misk.mcp.protocol.ListPromptsResult
import misk.mcp.protocol.ListResourceTemplatesResult
import misk.mcp.protocol.ListResourcesResult
import misk.mcp.protocol.ListToolsResult
import misk.mcp.protocol.McpException
import misk.mcp.protocol.McpHeaders
import misk.mcp.protocol.McpMetaKeys
import misk.mcp.protocol.McpMethod
import misk.mcp.protocol.PromptReference
import misk.mcp.protocol.PromptResponse
import misk.mcp.protocol.RPCError
import misk.mcp.protocol.ReadResourceRequest
import misk.mcp.protocol.ReadResourceRequestParams
import misk.mcp.protocol.ReadResourceResult
import misk.mcp.protocol.RequestMeta
import misk.mcp.protocol.ResourceResponse
import misk.mcp.protocol.ResourceTemplateReference
import misk.mcp.protocol.SUPPORTED_LEGACY_PROTOCOL_VERSIONS
import misk.mcp.protocol.SUPPORTED_PROTOCOL_VERSIONS
import misk.mcp.protocol.TextContent
import misk.mcp.protocol.ToolResponse
import okhttp3.Headers

/**
 * The protocol era of one request. Modern requests carry their version in `_meta`; legacy ones rely on `initialize`.
 */
internal enum class McpEra {
  Modern,
  Legacy,
}

/** The era of this request: modern when its `_meta` declares a protocol version, or for `server/discover`. */
internal fun JSONRPCRequest.era(): McpEra =
  when {
    method == McpMethod.INITIALIZE -> McpEra.Legacy
    meta()?.protocolVersion != null || method == McpMethod.SERVER_DISCOVER -> McpEra.Modern
    else -> McpEra.Legacy
  }

internal fun JSONRPCRequest.meta(): RequestMeta? = (params?.get("_meta") as? JsonObject)?.let(::RequestMeta)

/** A request refused before dispatch, and the HTTP status to send its error with. */
internal class McpRejection(val status: Int, val error: JSONRPCError)

/**
 * Routes JSON-RPC requests to the server's tools, resources, prompts and extensions, inline on the caller's coroutine.
 */
@OptIn(ExperimentalMiskApi::class)
internal class McpDispatcher(private val server: MiskMcpServer) {

  /**
   * Checks [request] against its Streamable HTTP [headers] and the rules of its era. Returns null when the request may
   * be passed to [respond].
   */
  fun validate(request: JSONRPCRequest, headers: Headers): McpRejection? {
    val meta = request.meta()
    val era = request.era()
    val invalid = headerError(request, meta, era, headers) ?: if (era == McpEra.Modern) modernMetaError(meta) else null
    if (invalid != null) return McpRejection(HTTP_BAD_REQUEST, JSONRPCError(id = request.id, error = invalid))
    if (era == McpEra.Legacy || servesModernMethod(request.method)) return null
    return McpRejection(HTTP_NOT_FOUND, errorFor(request, methodNotFound(request.method)))
  }

  private fun servesModernMethod(method: String): Boolean =
    method == McpMethod.SERVER_DISCOVER || capabilityEnabled(method)

  suspend fun respond(request: JSONRPCRequest): JSONRPCMessage =
    try {
      JSONRPCResponse(id = request.id, result = dispatch(request))
    } catch (e: McpException) {
      errorFor(request, e)
    } catch (e: Exception) {
      // Only this request's own cancellation propagates. A handler's timeout fails the request like any other
      // exception.
      currentCoroutineContext().ensureActive()
      logger.error(e) { "Error handling MCP request ${request.method}" }
      // The log has the details, which don't belong in a response to the client
      JSONRPCError(id = request.id, error = RPCError(RPCError.ErrorCode.INTERNAL_ERROR, "Internal error"))
    }

  private suspend fun dispatch(request: JSONRPCRequest): JsonObject =
    when (request.era()) {
      McpEra.Modern -> {
        // Refuse an untrusted echoed state before any handler runs, whether or not the handler reads it
        val state = currentCoroutineContext()[McpRequestContext]?.requestState
        if (state is RequestState.Invalid) throw invalidParams("requestState ${state.reason}")
        decorateModern(request.method, dispatchModern(request))
      }
      McpEra.Legacy -> dispatchLegacy(request)
    }

  /**
   * Modern requests repeat their version, method and name in headers, which must match the body. Legacy requests carry
   * only the version negotiated by `initialize`, or nothing, which means [DEFAULT_NEGOTIATED_PROTOCOL_VERSION].
   */
  private fun headerError(request: JSONRPCRequest, meta: RequestMeta?, era: McpEra, headers: Headers): RPCError? =
    when (era) {
      McpEra.Modern ->
        meta?.protocolVersion?.let { headerMismatch(McpHeaders.PROTOCOL_VERSION, headers, it) }
          ?: headerMismatch(McpHeaders.METHOD, headers, request.method)
          ?: nameOf(request)?.let { headerMismatch(McpHeaders.NAME, headers, it) }
      McpEra.Legacy -> legacyVersionError(request, headers[McpHeaders.PROTOCOL_VERSION])
    }

  private fun legacyVersionError(request: JSONRPCRequest, headerVersion: String?): RPCError? {
    if (request.method == McpMethod.INITIALIZE) return null
    val version = headerVersion ?: DEFAULT_NEGOTIATED_PROTOCOL_VERSION
    return when (version) {
      in SUPPORTED_PROTOCOL_VERSIONS ->
        RPCError(
          RPCError.ErrorCode.HEADER_MISMATCH,
          "${McpHeaders.PROTOCOL_VERSION} is $version but the request has no _meta.${McpMetaKeys.PROTOCOL_VERSION}",
        )
      !in SUPPORTED_LEGACY_PROTOCOL_VERSIONS -> unsupportedVersion(SUPPORTED_LEGACY_PROTOCOL_VERSIONS, version)
      else -> null
    }
  }

  private fun headerMismatch(name: String, headers: Headers, expected: String): RPCError? {
    val actual = headers[name]?.let(::decodeHeaderValue)
    if (actual == expected) return null
    return RPCError(
      RPCError.ErrorCode.HEADER_MISMATCH,
      "Header $name is ${actual?.let { "'$it'" } ?: "missing"}, but the request has '$expected'",
    )
  }

  private fun decodeHeaderValue(value: String): String? {
    if (!value.startsWith(BASE64_PREFIX) || !value.endsWith(BASE64_SUFFIX)) return value
    return try {
      String(Base64.getDecoder().decode(value.removePrefix(BASE64_PREFIX).removeSuffix(BASE64_SUFFIX)), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
      null
    }
  }

  private fun nameOf(request: JSONRPCRequest): String? {
    val key =
      when (request.method) {
        McpMethod.TOOLS_CALL,
        McpMethod.PROMPTS_GET -> "name"
        McpMethod.RESOURCES_READ -> "uri"
        else -> return null
      }
    return (request.params?.get(key) as? JsonPrimitive)?.contentOrNull
  }

  private fun modernMetaError(meta: RequestMeta?): RPCError? {
    val requested = meta?.protocolVersion ?: return missingMeta(McpMetaKeys.PROTOCOL_VERSION)
    if (meta[McpMetaKeys.CLIENT_CAPABILITIES] !is JsonObject) return missingMeta(McpMetaKeys.CLIENT_CAPABILITIES)
    if (requested !in SUPPORTED_PROTOCOL_VERSIONS) return unsupportedVersion(SUPPORTED_PROTOCOL_VERSIONS, requested)
    return null
  }

  private fun missingMeta(key: String) =
    RPCError(RPCError.ErrorCode.INVALID_PARAMS, "Missing required _meta field $key")

  private fun unsupportedVersion(supported: List<String>, requested: String) =
    RPCError(
      code = RPCError.ErrorCode.UNSUPPORTED_PROTOCOL_VERSION,
      message = "Unsupported protocol version: $requested",
      data =
        buildJsonObject {
          put("supported", JsonArray(supported.map(::JsonPrimitive)))
          put("requested", requested)
        },
    )

  private suspend fun dispatchModern(request: JSONRPCRequest): JsonObject =
    when (request.method) {
      McpMethod.SERVER_DISCOVER ->
        encode(
          DiscoverResult.serializer(),
          DiscoverResult(
            supportedVersions = SUPPORTED_PROTOCOL_VERSIONS,
            capabilities = server.capabilities,
            instructions = server.instructions,
          ),
        )
      else -> dispatchFeature(request, McpEra.Modern) ?: throw methodNotFound(request.method)
    }

  private suspend fun dispatchLegacy(request: JSONRPCRequest): JsonObject =
    when (request.method) {
      McpMethod.INITIALIZE -> {
        val params = decodeParams(request, InitializeRequestParams.serializer())
        val version =
          params.protocolVersion.takeIf { it in SUPPORTED_LEGACY_PROTOCOL_VERSIONS } ?: LATEST_LEGACY_PROTOCOL_VERSION
        encode(
          InitializeResult.serializer(),
          InitializeResult(
            protocolVersion = version,
            capabilities = server.legacyCapabilities,
            serverInfo = server.serverInfo,
            instructions = server.instructions,
          ),
        )
      }
      McpMethod.PING -> EmptyJsonObject
      else -> dispatchFeature(request, McpEra.Legacy) ?: throw methodNotFound(request.method)
    }

  /**
   * Handles the methods both eras share, and the extensions' methods for modern requests. Returns null when the method
   * is unknown or its capability is off.
   */
  private suspend fun dispatchFeature(request: JSONRPCRequest, era: McpEra): JsonObject? {
    if (!capabilityEnabled(request.method)) return null
    return when (request.method) {
      McpMethod.TOOLS_LIST ->
        encode(ListToolsResult.serializer(), ListToolsResult(tools = server.tools.values.map { it.definition }))
      McpMethod.TOOLS_CALL ->
        when (
          val response = callTool(CallToolRequest(decodeParams(request, CallToolRequestParams.serializer())), era)
        ) {
          is CallToolResult -> encode(CallToolResult.serializer(), response)
          is InputRequiredResult -> encodeInputRequired(response, era)
        }
      McpMethod.PROMPTS_LIST ->
        encode(ListPromptsResult.serializer(), ListPromptsResult(prompts = server.prompts.values.map { it.definition }))
      McpMethod.PROMPTS_GET ->
        when (val response = getPrompt(GetPromptRequest(decodeParams(request, GetPromptRequestParams.serializer())))) {
          is GetPromptResult -> encode(GetPromptResult.serializer(), response)
          is InputRequiredResult -> encodeInputRequired(response, era)
        }
      McpMethod.RESOURCES_LIST ->
        encode(
          ListResourcesResult.serializer(),
          ListResourcesResult(resources = server.resources.values.map { it.definition }),
        )
      McpMethod.RESOURCES_TEMPLATES_LIST ->
        encode(
          ListResourceTemplatesResult.serializer(),
          ListResourceTemplatesResult(resourceTemplates = server.resourceTemplates.map { it.definition }),
        )
      McpMethod.RESOURCES_READ ->
        when (
          val response =
            readResource(ReadResourceRequest(decodeParams(request, ReadResourceRequestParams.serializer())), era)
        ) {
          is ReadResourceResult -> encode(ReadResourceResult.serializer(), response)
          is InputRequiredResult -> encodeInputRequired(response, era)
        }
      McpMethod.COMPLETION_COMPLETE ->
        encode(
          CompleteResult.serializer(),
          complete(CompleteRequest(decodeParams(request, CompleteRequestParams.serializer()))),
        )
      else -> server.extensionMethods[request.method]?.takeIf { era == McpEra.Modern }?.handle?.invoke(request)
    }
  }

  private fun capabilityEnabled(method: String): Boolean {
    val capabilities = server.capabilities
    return when (method) {
      McpMethod.TOOLS_LIST,
      McpMethod.TOOLS_CALL -> capabilities.tools != null
      McpMethod.PROMPTS_LIST,
      McpMethod.PROMPTS_GET -> capabilities.prompts != null
      McpMethod.RESOURCES_LIST,
      McpMethod.RESOURCES_TEMPLATES_LIST,
      McpMethod.RESOURCES_READ -> capabilities.resources != null
      McpMethod.COMPLETION_COMPLETE -> capabilities.completions != null
      else -> method in server.extensionMethods
    }
  }

  private suspend fun callTool(request: CallToolRequest, era: McpEra): ToolResponse {
    val tool = server.tools[request.name]?.handler ?: throw invalidParams("Unknown tool: ${request.name}")
    val mark = TimeSource.Monotonic.markNow()
    var outcome = McpMetrics.ToolCallOutcome.Exception
    try {
      if (!server.authorized(request.name)) {
        outcome = McpMetrics.ToolCallOutcome.Unauthorized
        return CallToolResult.error("Not authorized to call tool ${request.name}")
      }
      val response = tool.handler(request).forEra(era)
      outcome = response.outcome
      return response
    } catch (e: McpException) {
      throw e
    } catch (e: Exception) {
      if (!currentCoroutineContext().isActive) {
        outcome = McpMetrics.ToolCallOutcome.Cancelled
        throw e
      }
      logger.error(e) { "Error executing tool ${request.name}" }
      return CallToolResult(
        content = listOf(TextContent("Error executing tool ${request.name}: ${e.message}")),
        isError = true,
      )
    } finally {
      server.mcpMetrics.mcpToolHandlerLatency(mark.elapsedNow(), server.name, server.version, request.name, outcome)
    }
  }

  /** Only a 2026-07-28 client can answer an input request, so a legacy tool call gets an error result instead. */
  private fun ToolResponse.forEra(era: McpEra): ToolResponse =
    if (this is InputRequiredResult && era == McpEra.Legacy) CallToolResult.error(LEGACY_INPUT_REQUIRED) else this

  private val ToolResponse.outcome: McpMetrics.ToolCallOutcome
    get() =
      if (this is CallToolResult && isError == true) McpMetrics.ToolCallOutcome.Error
      else McpMetrics.ToolCallOutcome.Success

  private suspend fun getPrompt(request: GetPromptRequest): PromptResponse {
    val prompt = server.prompts[request.name]?.handler ?: throw invalidParams("Unknown prompt: ${request.name}")
    val missing = prompt.arguments.filter { it.required == true && request.arguments?.get(it.name) == null }
    if (missing.isNotEmpty()) {
      throw invalidParams("Missing required arguments for prompt ${request.name}: ${missing.joinToString { it.name }}")
    }
    return prompt.handler(request)
  }

  private suspend fun readResource(request: ReadResourceRequest, era: McpEra): ResourceResponse {
    server.resources[request.uri]?.let {
      return it.handler.handler(request)
    }

    val (template, match) =
      server.resourceTemplates
        .mapNotNull { template -> template.uriTemplate.match(request.uri)?.let { template to it } }
        .maxByOrNull { (_, match) -> match }
        ?: throw McpException(
          code =
            when (era) {
              McpEra.Modern -> RPCError.ErrorCode.INVALID_PARAMS
              McpEra.Legacy -> RPCError.ErrorCode.RESOURCE_NOT_FOUND
            },
          message = "Resource not found",
          data = buildJsonObject { put("uri", request.uri) },
        )
    return template.handler.handler(request, match.variables)
  }

  /** Only a 2026-07-28 client can answer an input request. See [forEra] for tool calls. */
  private fun encodeInputRequired(result: InputRequiredResult, era: McpEra): JsonObject =
    when (era) {
      McpEra.Modern -> encode(InputRequiredResult.serializer(), result)
      McpEra.Legacy -> throw McpException(RPCError.ErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY, LEGACY_INPUT_REQUIRED)
    }

  private suspend fun complete(request: CompleteRequest): CompleteResult {
    val provider = server.completionProviders[request.ref.key]
    if (provider == null) {
      val known =
        when (val ref = request.ref) {
          is PromptReference -> ref.name in server.prompts
          is ResourceTemplateReference -> server.resourceTemplates.any { it.definition.uriTemplate == ref.uri }
        }
      if (!known) throw invalidParams("Unknown completion reference: ${request.ref.key}")
      return CompleteResult(CompleteResult.Completion(values = emptyList(), total = 0, hasMore = false))
    }
    val values = provider.complete(request)
    return CompleteResult(
      CompleteResult.Completion(
        values = values.take(CompleteResult.Completion.MAX_VALUES),
        total = values.size,
        hasMore = values.size > CompleteResult.Completion.MAX_VALUES,
      )
    )
  }

  private fun decorateModern(method: String, result: JsonObject): JsonObject {
    val meta = (result["_meta"] as? JsonObject).orEmpty() + (McpMetaKeys.SERVER_INFO to encode(server.serverInfo))
    return buildJsonObject {
      result.forEach { (key, value) -> put(key, value) }
      if ("resultType" !in result) put("resultType", "complete")
      put("_meta", JsonObject(meta))
      cacheHints(method)?.let { hints ->
        put("ttlMs", hints.ttlMs)
        put("cacheScope", McpJson.encodeToJsonElement(CacheScope.serializer(), hints.scope))
      }
    }
  }

  private fun cacheHints(method: String): CacheHints? =
    if (method in CORE_METHODS) CORE_CACHE_HINTS[method] else server.extensionMethods[method]?.cacheHints

  private fun <T> decodeParams(request: JSONRPCRequest, deserializer: KSerializer<T>): T =
    try {
      McpJson.decodeFromJsonElement(deserializer, request.params ?: EmptyJsonObject)
    } catch (e: SerializationException) {
      throw invalidParams("Invalid params for ${request.method}: ${e.message}")
    } catch (e: IllegalArgumentException) {
      throw invalidParams("Invalid params for ${request.method}: ${e.message}")
    }

  private fun <T> encode(serializer: KSerializer<T>, value: T): JsonObject =
    McpJson.encodeToJsonElement(serializer, value).jsonObject

  private fun encode(value: Implementation): JsonElement =
    McpJson.encodeToJsonElement(Implementation.serializer(), value)

  private fun errorFor(request: JSONRPCRequest, e: McpException) =
    JSONRPCError(id = request.id, error = RPCError(e.code, e.message ?: "MCP error ${e.code}", e.data))

  private fun invalidParams(message: String) = McpException(RPCError.ErrorCode.INVALID_PARAMS, message)

  private fun methodNotFound(method: String) =
    McpException(RPCError.ErrorCode.METHOD_NOT_FOUND, "Method not found: $method")

  companion object {
    private val logger = getLogger<McpDispatcher>()

    private const val LEGACY_INPUT_REQUIRED =
      "This request needs more input, which requires a client that supports MCP 2026-07-28"

    private const val BASE64_PREFIX = "=?base64?"
    private const val BASE64_SUFFIX = "?="

    /** The methods misk-mcp serves itself. Extensions can't serve these. */
    val CORE_METHODS =
      setOf(
        McpMethod.SERVER_DISCOVER,
        McpMethod.INITIALIZE,
        McpMethod.PING,
        McpMethod.TOOLS_LIST,
        McpMethod.TOOLS_CALL,
        McpMethod.PROMPTS_LIST,
        McpMethod.PROMPTS_GET,
        McpMethod.RESOURCES_LIST,
        McpMethod.RESOURCES_TEMPLATES_LIST,
        McpMethod.RESOURCES_READ,
        McpMethod.COMPLETION_COMPLETE,
      )

    private val CORE_CACHE_HINTS =
      listOf(
          McpMethod.SERVER_DISCOVER,
          McpMethod.TOOLS_LIST,
          McpMethod.PROMPTS_LIST,
          McpMethod.RESOURCES_LIST,
          McpMethod.RESOURCES_TEMPLATES_LIST,
          McpMethod.RESOURCES_READ,
        )
        .associateWith { CacheHints.Uncached }
  }
}
