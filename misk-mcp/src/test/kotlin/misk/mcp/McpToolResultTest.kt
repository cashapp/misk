@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import misk.annotation.ExperimentalMiskApi
import misk.mcp.protocol.CallToolRequest
import misk.mcp.protocol.CallToolRequestParams
import misk.mcp.protocol.CallToolResult
import misk.mcp.protocol.EmptyJsonObject
import misk.mcp.protocol.TextContent
import misk.mcp.testing.callForTest
import org.junit.jupiter.api.Test

class McpToolResultTest {
  @Serializable data class EchoInput(val text: String)

  @Serializable data class EchoOutput(val echoed: String)

  object Shadow {
    interface McpTool<T>
  }

  abstract class EchoBase<I : Any> : StructuredMcpTool<I, EchoOutput>()

  /** Lists a same-named supertype first, and gets its output type through a generic base. */
  class ShadowedEchoTool : Shadow.McpTool<String>, EchoBase<EchoInput>() {
    override val name = "echo"
    override val description = "Echoes its input"

    override suspend fun handle(input: EchoInput): ToolResult = ToolResult(EchoOutput(input.text))
  }

  class UnstructuredTool(private val isError: Boolean) : StructuredMcpToolEmptyInput<EchoOutput>() {
    override val name = "unstructured"
    override val description = "Returns plain content"

    override suspend fun handle(): ToolResult = ToolResult(TextContent("not structured"), isError = isError)
  }

  class PrimitiveOutputTool : StructuredMcpToolEmptyInput<String>() {
    override val name = "primitive"
    override val description = "Returns a string"

    override suspend fun handle(): ToolResult = ToolResult("hi")
  }

  @Test
  fun `input and output types resolve against McpTool and StructuredMcpTool themselves`() = runTest {
    val request = CallToolRequest(CallToolRequestParams("echo", arguments = buildJsonObject { put("text", "hi") }))

    val result = ShadowedEchoTool().call(request)

    assertEquals(buildJsonObject { put("echoed", "hi") }, result.structuredContent)
    assertEquals(listOf("echoed"), ShadowedEchoTool().outputSchema.required)
  }

  @Test
  fun `callForTest returns the result the server sends`() = runTest {
    val result = ShadowedEchoTool().callForTest(EchoInput("hi"))

    val structured = buildJsonObject { put("echoed", "hi") }
    assertEquals(
      CallToolResult(
        content = listOf(TextContent(structured.toString())),
        isError = false,
        structuredContent = structured,
        meta = EmptyJsonObject,
      ),
      result,
    )
  }

  @Test
  fun `a structured tool must return structured output unless isError is set`() = runTest {
    val request = CallToolRequest(CallToolRequestParams("unstructured"))

    assertFailsWith<IllegalStateException> { UnstructuredTool(isError = false).call(request) }
    assertTrue(UnstructuredTool(isError = true).call(request).isError == true)
  }

  @Test
  fun `a structured tool's output must encode to a JSON object`() = runTest {
    val error =
      assertFailsWith<IllegalStateException> {
        PrimitiveOutputTool().call(CallToolRequest(CallToolRequestParams("primitive")))
      }

    assertEquals(
      "Tool 'primitive' must return output that encodes to a JSON object, but its kotlin.String output encoded to \"hi\"",
      error.message,
    )
  }
}

private suspend fun McpTool<*>.call(request: CallToolRequest) = handler(request) as CallToolResult
