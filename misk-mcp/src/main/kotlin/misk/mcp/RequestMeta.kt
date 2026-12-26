package misk.mcp

import kotlinx.coroutines.currentCoroutineContext
import misk.annotation.ExperimentalMiskApi
import misk.mcp.internal.McpRequestContext
import misk.mcp.internal.TestRequestMeta
import misk.mcp.protocol.RequestMeta

/**
 * The `_meta` of the tool call, prompt or resource read being handled. Returns null when the request has no `_meta`, or
 * outside an MCP handler.
 *
 * A 2026-07-28 client also sends the protocol's own keys in `_meta`, such as its version and client info. In a unit
 * test, `withRequestMeta` from misk-mcp's test fixtures sets the value outside a request.
 */
@ExperimentalMiskApi
suspend fun requestMeta(): RequestMeta? {
  val context = currentCoroutineContext()
  val request = context[McpRequestContext] ?: return context[TestRequestMeta]?.meta
  return request.meta
}
