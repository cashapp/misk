@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.google.inject.Module
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import misk.MiskCaller
import misk.MiskTestingServiceModule
import misk.annotation.ExperimentalMiskApi
import misk.inject.KAbstractModule
import misk.mcp.action.McpPost
import misk.mcp.action.McpStreamManager
import misk.mcp.action.McpWebSocket
import misk.mcp.action.handleMessage
import misk.mcp.config.McpConfig
import misk.mcp.config.McpServerConfig
import misk.mcp.testing.asMcpStreamableHttpClient
import misk.mcp.testing.asMcpWebSocketClient
import misk.scope.ActionScoped
import misk.security.authz.AccessControlModule
import misk.security.authz.Authenticated
import misk.security.authz.MiskCallerAuthenticator
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.HttpCall
import misk.web.RequestBody
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.actions.WebAction
import misk.web.actions.WebSocket
import misk.web.jetty.JettyService
import misk.web.sse.ServerSentEvent
import okhttp3.OkHttpClient

@MiskTest(startService = true)
internal class McpToolAccessControlActionTest {
  @MiskTestModule
  val module: Module =
    object : KAbstractModule() {
      override fun configure() {
        install(
          McpServerModule.create(SERVER_NAME, McpConfig(mapOf(SERVER_NAME to McpServerConfig(version = "1.0.0"))))
        )
        install(AccessControlModule())
        multibind<MiskCallerAuthenticator>().to<HeaderCapabilitiesAuthenticator>()
        multibind<McpToolAuthorizer.Factory>().toInstance(McpToolAuthorizerTest.RequiresAllFactory)
        install(McpToolModule.create<PublicTool>())
        install(McpToolModule.create<AdminTool>())
        install(WebActionModule.create<AccessControlMcpAction>())
        install(WebServerTestingModule())
        install(MiskTestingServiceModule())
      }
    }

  @Inject lateinit var jettyService: JettyService

  @Test
  fun `streamable http gates tools call by caller`() = runBlocking {
    assertAccessControl { capabilities ->
      clientFor(capabilities).asMcpStreamableHttpClient(jettyService.httpServerUrl)
    }
  }

  @Test
  fun `websocket gates tools call by caller`() = runBlocking {
    assertAccessControl { capabilities -> clientFor(capabilities).asMcpWebSocketClient(jettyService.httpServerUrl) }
  }

  private suspend fun assertAccessControl(connect: suspend (capabilities: List<String>) -> Client) {
    // The route's access annotations apply to every tool, including unrestricted ones.
    assertFails { connect(emptyList()).close() }
    assertFails { connect(listOf(ADMIN_CAPABILITY)).close() }

    withClient(connect(listOf(MCP_CAPABILITY))) { client ->
      assertEquals(setOf(PUBLIC_TOOL, ADMIN_TOOL), client.toolNames())
      assertEquals("Not authorized to call tool $ADMIN_TOOL", client.callText(ADMIN_TOOL, mapOf("target" to "prod")))
      assertEquals("public-ok", client.callText(PUBLIC_TOOL))
    }

    withClient(connect(listOf(MCP_CAPABILITY, ADMIN_CAPABILITY))) { client ->
      assertEquals("locked:prod", client.callText(ADMIN_TOOL, mapOf("target" to "prod")))
    }
  }

  private suspend fun withClient(client: Client, block: suspend (Client) -> Unit) {
    try {
      block(client)
    } finally {
      client.close()
    }
  }

  private suspend fun Client.toolNames(): Set<String> = listTools().tools.map { it.name }.toSet()

  private suspend fun Client.callText(name: String, arguments: Map<String, Any?> = emptyMap()): String =
    (callTool(name, arguments).content.single() as TextContent).text

  private fun clientFor(capabilities: List<String>): OkHttpClient =
    OkHttpClient.Builder()
      .addInterceptor { chain ->
        val request = chain.request()
        chain.proceed(
          if (capabilities.isEmpty()) request
          else request.newBuilder().header(CAPABILITIES_HEADER, capabilities.joinToString(",")).build()
        )
      }
      .build()

  internal class AccessControlMcpAction @Inject constructor(private val mcpStreamManager: McpStreamManager) :
    WebAction {
    @McpPost
    @Authenticated(capabilities = [MCP_CAPABILITY])
    suspend fun mcpPost(@RequestBody message: JSONRPCMessage, sendChannel: SendChannel<ServerSentEvent>) {
      mcpStreamManager.withSseChannel(sendChannel) { handleMessage(message) }
    }

    @McpWebSocket
    @Authenticated(capabilities = [MCP_CAPABILITY])
    fun handleWebSocket(webSocket: WebSocket) = mcpStreamManager.withWebSocket(webSocket)
  }

  @Singleton
  class HeaderCapabilitiesAuthenticator @Inject constructor(private val httpCall: ActionScoped<HttpCall>) :
    MiskCallerAuthenticator {
    override fun getAuthenticatedCaller(): MiskCaller? {
      val header = httpCall.get().requestHeaders[CAPABILITIES_HEADER] ?: return null
      return MiskCaller(user = "test-user", capabilities = header.split(",").map { it.trim() }.toSet())
    }
  }

  @Serializable data class AdminInput(val target: String)

  class PublicTool @Inject constructor() : McpToolEmptyInput() {
    override val name = PUBLIC_TOOL
    override val description = "Restricted only by the route"

    override suspend fun handle(): ToolResult = ToolResult(TextContent("public-ok"))
  }

  class AdminTool @Inject constructor() : McpTool<AdminInput>() {
    override val name = ADMIN_TOOL
    override val description = "Requires the admin capability"

    @McpToolAuthorizerTest.RequiresAll(ADMIN_CAPABILITY)
    override suspend fun handle(input: AdminInput): ToolResult = ToolResult(TextContent("locked:${input.target}"))
  }

  private companion object {
    const val SERVER_NAME = "access-control-test"
    const val CAPABILITIES_HEADER = "X-Test-Capabilities"
    const val MCP_CAPABILITY = "mcp"
    const val ADMIN_CAPABILITY = "admin"
    const val PUBLIC_TOOL = "public_tool"
    const val ADMIN_TOOL = "admin_tool"
  }
}
