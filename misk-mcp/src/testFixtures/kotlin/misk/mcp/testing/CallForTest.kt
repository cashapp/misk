package misk.mcp.testing

import misk.annotation.ExperimentalMiskApi
import misk.mcp.McpTool
import misk.mcp.protocol.CallToolResult

/**
 * Calls [McpTool.handle] with [input] and returns the [CallToolResult] that the server would send: the content, the
 * structured content of a [misk.mcp.StructuredMcpTool], `isError` and `_meta`. It converts the result with the server's
 * own code, so a unit test sees the wire format without starting a server.
 *
 * For a tool without input, pass [misk.mcp.EmptyInput].
 */
@ExperimentalMiskApi
suspend fun <I : Any> McpTool<I>.callForTest(input: I): CallToolResult = encodeResult(handle(input))
