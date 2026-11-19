@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import misk.annotation.ExperimentalMiskApi
import misk.mcp.protocol.CallToolRequest
import misk.mcp.protocol.CallToolRequestParams
import misk.mcp.protocol.CallToolResult
import misk.mcp.protocol.TextContent
import org.junit.jupiter.api.Test

class McpToolHandleArgumentsTest {

  @Serializable data class RequiredInput(val text: String)

  @Serializable data class DefaultedInput(val limit: Int = 10)

  @Serializable data class StatusOutput(val status: String)

  private class EchoTool : McpTool<RequiredInput>() {
    override val name = "echo"
    override val description = "Echoes required text"

    override suspend fun handle(input: RequiredInput): ToolResult = ToolResult(TextContent(input.text))
  }

  private class PingTool : McpToolEmptyInput() {
    override val name = "ping"
    override val description = "Replies pong"

    override suspend fun handle(): ToolResult = ToolResult(TextContent("pong"))
  }

  private class StatusTool : StructuredMcpToolEmptyInput<StatusOutput>() {
    override val name = "status"
    override val description = "Returns structured status"

    override suspend fun handle(): ToolResult = ToolResult(StatusOutput(status = "ok"))
  }

  private class DefaultedTool : McpTool<DefaultedInput>() {
    override val name = "list_items"
    override val description = "Uses defaulted input properties"

    override suspend fun handle(input: DefaultedInput): ToolResult = ToolResult(TextContent("limit=${input.limit}"))
  }

  @Test
  fun `handler decodes omitted arguments for McpToolEmptyInput`() = runTest {
    val result = PingTool().call(CallToolRequest(CallToolRequestParams(name = "ping")))

    assertNotEquals(true, result.isError)
    assertEquals("pong", (result.content.single() as TextContent).text)
  }

  @Test
  fun `handler decodes omitted arguments for StructuredMcpToolEmptyInput`() = runTest {
    val result = StatusTool().call(CallToolRequest(CallToolRequestParams(name = "status")))

    assertNotEquals(true, result.isError)
    assertEquals(StatusOutput(status = "ok"), assertNotNull(result.structuredContent).decode<StatusOutput>())
  }

  @Test
  fun `handler decodes omitted arguments when input properties have defaults`() = runTest {
    val result = DefaultedTool().call(CallToolRequest(CallToolRequestParams(name = "list_items")))

    assertNotEquals(true, result.isError)
    assertEquals("limit=10", (result.content.single() as TextContent).text)
  }

  @Test
  fun `handler returns error result when required arguments are omitted`() = runTest {
    val result = EchoTool().call(CallToolRequest(CallToolRequestParams(name = "echo")))

    assertEquals(true, result.isError)
  }
}

private suspend fun McpTool<*>.call(request: CallToolRequest) = handler(request) as CallToolResult
