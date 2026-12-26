package misk.mcp.testing

import misk.annotation.ExperimentalMiskApi
import misk.mcp.McpTool
import misk.mcp.protocol.CallToolResult
import misk.mcp.protocol.InputRequiredResult

/**
 * Calls [McpTool.handle] with [input] and returns the [CallToolResult] that the server would send: the content, the
 * structured content of a [misk.mcp.StructuredMcpTool], `isError` and `_meta`. It converts the result with the server's
 * own code, so a unit test sees the wire format without starting a server.
 *
 * For a tool without input, pass [misk.mcp.EmptyInput]. A tool that asks for input with `inputRequired` needs a real
 * request, so test it end to end with [McpTestClient] and an [McpTestClient.InputHandler]; here it fails.
 */
@ExperimentalMiskApi
suspend fun <I : Any> McpTool<I>.callForTest(input: I): CallToolResult =
  when (val response = encodeResult(handle(input))) {
    is CallToolResult -> response
    is InputRequiredResult ->
      error("Tool '$name' asked for input, which needs a real request. Test it with McpTestClient and an InputHandler.")
  }
