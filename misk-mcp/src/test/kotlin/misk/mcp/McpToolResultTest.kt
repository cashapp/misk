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

  @Serializable data class Wrapped<T>(val value: T)

  abstract class PassThroughBase<I : Any, O : Any> : StructuredMcpTool<Wrapped<I>, O>()

  abstract class FixedBase : PassThroughBase<EchoInput, EchoOutput>()

  /** Gets its types from a generic base that passes them through, fixed by a non-generic class in between. */
  class DeepEchoTool : FixedBase() {
    override val name = "deep_echo"
    override val description = "Echoes its wrapped input"

    override suspend fun handle(input: Wrapped<EchoInput>): ToolResult = ToolResult(EchoOutput(input.value.text))
  }

  abstract class OuterBase<A : Any, B : Any> : PassThroughBase<A, B>()

  /** Gets its types through two generic levels. */
  class TwoLevelEchoTool : OuterBase<EchoInput, EchoOutput>() {
    override val name = "two_level_echo"
    override val description = "Echoes its wrapped input"

    override suspend fun handle(input: Wrapped<EchoInput>): ToolResult = ToolResult(EchoOutput(input.value.text))
  }

  abstract class SwappedBase<O : Any, I : Any> : StructuredMcpTool<Wrapped<I>, O>()

  /** Gets its types from a base that declares them in the other order. */
  class SwappedEchoTool : SwappedBase<EchoOutput, EchoInput>() {
    override val name = "swapped_echo"
    override val description = "Echoes its wrapped input"

    override suspend fun handle(input: Wrapped<EchoInput>): ToolResult = ToolResult(EchoOutput(input.value.text))
  }

  /** Builds a tool as an anonymous class inside a generic class, so no class names the tool's output type. */
  abstract class EngineHost<O : Any>(private val output: O) {
    val engine =
      object : StructuredMcpTool<EchoInput, O>() {
        override val name = "engine"
        override val description = "Returns its host's output"

        override suspend fun handle(input: EchoInput): ToolResult = ToolResult(output)
      }
  }

  class EchoEngineHost : EngineHost<EchoOutput>(EchoOutput("hi"))

  /** Leaves its output type to whoever creates it, so the type is erased at runtime. */
  class GenericOutputTool<O : Any> : StructuredMcpTool<EchoInput, O>() {
    override val name = "generic_output"
    override val description = "Has no fixed output type"

    override suspend fun handle(input: EchoInput): ToolResult = error("never called")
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
  fun `types passed through generic bases resolve to the class that fixes them`() = runTest {
    for (tool in listOf(DeepEchoTool(), TwoLevelEchoTool(), SwappedEchoTool())) {
      val result = tool.callForTest(Wrapped(EchoInput("hi")))

      assertEquals(buildJsonObject { put("echoed", "hi") }, result.structuredContent, tool.name)
      assertEquals(listOf("value"), tool.inputSchema.required, tool.name)
      assertEquals(listOf("echoed"), tool.outputSchema.required, tool.name)
    }
  }

  @Test
  fun `a tool that can't name its output type encodes by the result's class`() = runTest {
    val result = EchoEngineHost().engine.callForTest(EchoInput("ignored"))

    assertEquals(buildJsonObject { put("echoed", "hi") }, result.structuredContent)
  }

  @Test
  fun `a type that no class fixes fails with the tool's name`() {
    val error = assertFailsWith<IllegalStateException> { GenericOutputTool<EchoOutput>().outputSchema }

    assertTrue(error.message!!.contains(GenericOutputTool::class.java.name), error.message)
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
