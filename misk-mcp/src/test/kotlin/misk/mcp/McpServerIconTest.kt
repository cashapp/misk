@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.google.inject.Module
import io.modelcontextprotocol.kotlin.sdk.types.Icon
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import jakarta.inject.Inject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.runBlocking
import misk.MiskTestingServiceModule
import misk.annotation.ExperimentalMiskApi
import misk.inject.KAbstractModule
import misk.mcp.action.McpPost
import misk.mcp.action.McpStreamManager
import misk.mcp.action.McpWebSocket
import misk.mcp.action.handleMessage
import misk.mcp.config.McpConfig
import misk.mcp.config.McpIconConfig
import misk.mcp.config.McpServerConfig
import misk.mcp.testing.asMcpStreamableHttpClient
import misk.mcp.testing.asMcpWebSocketClient
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.RequestBody
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.actions.WebAction
import misk.web.actions.WebSocket
import misk.web.jetty.JettyService
import misk.web.sse.ServerSentEvent
import okhttp3.OkHttpClient

internal class McpServerIconTestAction @Inject constructor(private val mcpStreamManager: McpStreamManager) : WebAction {
  @McpPost
  suspend fun mcpPost(@RequestBody message: JSONRPCMessage, sendChannel: SendChannel<ServerSentEvent>) {
    mcpStreamManager.withSseChannel(sendChannel) { handleMessage(message) }
  }

  @McpWebSocket fun handleWebSocket(webSocket: WebSocket) = mcpStreamManager.withWebSocket(webSocket)
}

@MiskTest(startService = true)
internal class McpServerIconTest {
  @MiskTestModule
  val module: Module =
    object : KAbstractModule() {
      override fun configure() {
        install(McpServerModule.create(SERVER_NAME, SERVER_CONFIG))
        install(WebActionModule.create<McpServerIconTestAction>())
        install(WebServerTestingModule())
        install(MiskTestingServiceModule())
      }
    }

  @Inject lateinit var jettyService: JettyService

  private val okHttpClient = OkHttpClient()

  @Test
  fun `streamable http initialize returns configured server icons`() = runBlocking {
    val mcpClient = okHttpClient.asMcpStreamableHttpClient(jettyService.httpServerUrl, "/mcp")
    try {
      assertEquals(expected = EXPECTED_SERVER_INFO, actual = mcpClient.serverVersion)
    } finally {
      mcpClient.close()
    }
  }

  @Test
  fun `websocket initialize returns configured server icons`() = runBlocking {
    val mcpClient = okHttpClient.asMcpWebSocketClient(jettyService.httpServerUrl, "/mcp")
    try {
      assertEquals(expected = EXPECTED_SERVER_INFO, actual = mcpClient.serverVersion)
    } finally {
      mcpClient.close()
    }
  }

  companion object {
    private const val SERVER_NAME = "mcp-server-icon-test-server"

    private val CONFIGURED_ICONS =
      listOf(
        McpIconConfig(
          src = "https://example.com/icon-light.png",
          mime_type = "image/png",
          sizes = listOf("48x48", "96x96"),
          theme = "light",
        ),
        McpIconConfig(
          src = "https://example.com/icon-dark.svg",
          mime_type = "image/svg+xml",
          sizes = listOf("any"),
          theme = "dark",
        ),
      )

    private val SERVER_CONFIG =
      McpConfig(mapOf(SERVER_NAME to McpServerConfig(version = "1.0.0", icons = CONFIGURED_ICONS)))

    private val EXPECTED_ICONS =
      listOf(
        Icon(
          src = "https://example.com/icon-light.png",
          mimeType = "image/png",
          sizes = listOf("48x48", "96x96"),
          theme = Icon.Theme.Light,
        ),
        Icon(
          src = "https://example.com/icon-dark.svg",
          mimeType = "image/svg+xml",
          sizes = listOf("any"),
          theme = Icon.Theme.Dark,
        ),
      )

    private val EXPECTED_SERVER_INFO = Implementation(name = SERVER_NAME, version = "1.0.0", icons = EXPECTED_ICONS)
  }
}
