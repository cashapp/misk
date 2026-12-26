@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.google.inject.Module
import jakarta.inject.Inject
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import misk.annotation.ExperimentalMiskApi
import misk.inject.KAbstractModule
import misk.mcp.McpProtocolTest.Companion.mcpTestModule
import misk.mcp.config.McpServerConfig
import misk.mcp.internal.CacheHints
import misk.mcp.internal.McpExtension
import misk.mcp.internal.McpMethodHandler
import misk.mcp.protocol.CacheScope
import misk.mcp.protocol.ClientCapabilities
import misk.mcp.protocol.GetPromptRequest
import misk.mcp.protocol.GetPromptResult
import misk.mcp.protocol.JSONRPCError
import misk.mcp.protocol.JSONRPCRequest
import misk.mcp.protocol.JSONRPCResponse
import misk.mcp.protocol.LATEST_LEGACY_PROTOCOL_VERSION
import misk.mcp.protocol.McpException
import misk.mcp.protocol.McpMethod
import misk.mcp.protocol.PromptArgument
import misk.mcp.protocol.RPCError
import misk.mcp.protocol.ReadResourceRequest
import misk.mcp.protocol.ReadResourceResult
import misk.mcp.protocol.TextContent
import misk.mcp.testing.McpTestClient
import misk.scope.ActionScoped
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.jetty.JettyService
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class McpExtensionTest {
  @MiskTestModule
  val module: Module =
    mcpTestModule(
      McpToolModule.create<RequiresExtensionTool>(),
      McpResourceModule.create<MetaResource>(),
      McpResourceTemplateModule.create<MetaResourceTemplate>(),
      object : KAbstractModule() {
        override fun configure() {
          multibind<McpExtension>().toInstance(TestExtension)
        }
      },
    )

  @Inject lateinit var jettyService: JettyService
  @Inject lateinit var mcpMetrics: McpMetrics

  private val url by lazy { jettyService.httpServerUrl.resolve("/mcp")!! }
  private val modern by lazy { McpTestClient(OkHttpClient(), url) }
  private val legacy by lazy { McpTestClient(OkHttpClient(), url, LATEST_LEGACY_PROTOCOL_VERSION) }

  @Test
  fun `the server declares its extensions to 2026-07-28 clients only`() = runTest {
    assertEquals(mapOf(TestExtension.id to TestExtension.settings), modern.discover().capabilities.extensions)
    assertNull(legacy.initialize().capabilities.extensions)
  }

  @Test
  fun `an extension's methods answer 2026-07-28 clients only`() = runTest {
    val params = buildJsonObject { put("text", "hi") }

    assertEquals("hi", modern.request("test/echo", params)["echo"]?.jsonPrimitive?.content)
    val legacyError = assertFailsWith<McpException> { legacy.request("test/echo", params) }
    assertEquals(RPCError.ErrorCode.METHOD_NOT_FOUND, legacyError.code)
  }

  @Test
  fun `an extension method chooses its cache hints`() = runTest {
    val cached = modern.request("test/cached", null)
    val uncached = modern.request("test/echo", buildJsonObject { put("text", "hi") })

    assertEquals(60_000, cached["ttlMs"]?.jsonPrimitive?.content?.toInt())
    assertEquals("public", cached["cacheScope"]?.jsonPrimitive?.content)
    assertNull(uncached["ttlMs"])
    assertNull(uncached["cacheScope"])
  }

  @Test
  fun `a method no extension serves is not found`() = runTest {
    val modernResponse = modern.send(modern.newRequest("test/unbound"))
    assertEquals(HTTP_NOT_FOUND, modernResponse.code)
    assertEquals(RPCError.ErrorCode.METHOD_NOT_FOUND, (modernResponse.reply as JSONRPCError).error.code)

    val legacyError = assertFailsWith<McpException> { legacy.request("test/unbound", null) }
    assertEquals(RPCError.ErrorCode.METHOD_NOT_FOUND, legacyError.code)
  }

  @Test
  fun `requireClientExtension returns the client's settings for the extension`() = runTest {
    val client =
      McpTestClient(
        OkHttpClient(),
        url,
        capabilities = ClientCapabilities(extensions = mapOf(TestExtension.id to clientSettings)),
      )

    val result = client.callTool("requires-extension")

    assertEquals(clientSettings.toString(), (result.content.single() as TextContent).text)
  }

  @Test
  fun `requireClientExtension fails with -32021 for a client without the extension, in both eras`() = runTest {
    val capabilities = ClientCapabilities(extensions = mapOf(TestExtension.id to clientSettings))
    val legacyWithExtension = McpTestClient(OkHttpClient(), url, LATEST_LEGACY_PROTOCOL_VERSION, capabilities)

    for (client in listOf(modern, legacyWithExtension)) {
      val error = assertFailsWith<McpException> { client.callTool("requires-extension") }

      assertEquals(RPCError.ErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY, error.code)
      val required = error.data!!.jsonObject["requiredCapabilities"]!!.jsonObject["extensions"]!!.jsonObject
      assertEquals(setOf(TestExtension.id), required.keys)
    }
  }

  @Test
  fun `resources and resource templates list their _meta`() = runTest {
    assertEquals(resourceMeta, modern.listResources().resources.single().meta)
    assertEquals(resourceMeta, modern.listResourceTemplates().resourceTemplates.single().meta)
  }

  @Test
  fun `lists are sorted whatever the registration order`() = runTest {
    val names = listOf("delta", "alpha", "charlie", "bravo", "echo")
    repeat(5) { seed ->
      val random = Random(seed)
      val server =
        MiskMcpServer(
          name = "ordering",
          version = "1",
          config = McpServerConfig("1"),
          tools = names.shuffled(random).map(::NamedTool).toSet(),
          resources = names.shuffled(random).map(::NamedResource).toSet(),
          resourceTemplates = names.shuffled(random).map(::NamedResourceTemplate).toSet(),
          prompts = names.shuffled(random).map(::NamedPrompt).toSet(),
          completionProviders = emptySet(),
          mcpMetrics = mcpMetrics,
          caller = ActionScoped.of(null),
        )

      assertEquals(names.sorted(), server.list(McpMethod.TOOLS_LIST, "tools", "name"))
      assertEquals(names.sorted(), server.list(McpMethod.PROMPTS_LIST, "prompts", "name"))
      assertEquals(names.sorted().map { "test://$it" }, server.list(McpMethod.RESOURCES_LIST, "resources", "uri"))
      assertEquals(
        names.sorted().map { "test://$it/{id}" },
        server.list(McpMethod.RESOURCES_TEMPLATES_LIST, "resourceTemplates", "uriTemplate"),
      )
    }
  }

  private suspend fun MiskMcpServer.list(method: String, items: String, key: String): List<String> {
    val result = (dispatcher.respond(JSONRPCRequest(method = method)) as JSONRPCResponse).result
    return result[items]!!.jsonArray.map { it.jsonObject[key]!!.jsonPrimitive.content }
  }

  object TestExtension : McpExtension {
    override val id = "com.example/test"
    override val settings = buildJsonObject { put("version", "1") }
    override val methods =
      mapOf(
        "test/echo" to
          McpMethodHandler { request ->
            buildJsonObject { put("echo", request.params!!["text"]!!.jsonPrimitive.content) }
          },
        "test/cached" to
          McpMethodHandler(CacheHints(ttlMs = 60_000, scope = CacheScope.Public)) { JsonObject(emptyMap()) },
      )
  }

  class RequiresExtensionTool @Inject constructor() : McpToolEmptyInput() {
    override val name = "requires-extension"
    override val description = "Returns the client's settings for the test extension"

    override suspend fun handle(): ToolResult =
      ToolResult(TextContent(requireClientExtension(TestExtension.id).toString()))
  }

  class MetaResource @Inject constructor() : McpResource {
    override val uri = "test://meta"
    override val name = "meta"
    override val description = "A resource with _meta"
    override val meta = resourceMeta

    override suspend fun handler(request: ReadResourceRequest) = ReadResourceResult(contents = emptyList())
  }

  class MetaResourceTemplate @Inject constructor() : McpResourceTemplate {
    override val uriTemplate = "test://meta/{id}"
    override val name = "meta-template"
    override val description = "A resource template with _meta"
    override val meta = resourceMeta

    override suspend fun handler(request: ReadResourceRequest, variables: Map<String, String>) =
      ReadResourceResult(contents = emptyList())
  }

  class NamedTool(override val name: String) : McpToolEmptyInput() {
    override val description = name

    override suspend fun handle(): ToolResult = ToolResult(TextContent(name))
  }

  class NamedResource(override val name: String) : McpResource {
    override val uri = "test://$name"
    override val description = name

    override suspend fun handler(request: ReadResourceRequest) = ReadResourceResult(contents = emptyList())
  }

  class NamedResourceTemplate(override val name: String) : McpResourceTemplate {
    override val uriTemplate = "test://$name/{id}"
    override val description = name

    override suspend fun handler(request: ReadResourceRequest, variables: Map<String, String>) =
      ReadResourceResult(contents = emptyList())
  }

  class NamedPrompt(override val name: String) : McpPrompt {
    override val description = name
    override val arguments = emptyList<PromptArgument>()

    override suspend fun handler(request: GetPromptRequest) = GetPromptResult(messages = emptyList())
  }

  companion object {
    private val clientSettings = buildJsonObject { putJsonObject("modes") { put("inline", true) } }
    private val resourceMeta = buildJsonObject { put("com.example/owner", "team-a") }
  }
}
