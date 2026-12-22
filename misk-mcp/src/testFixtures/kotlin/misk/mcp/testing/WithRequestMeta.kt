package misk.mcp.testing

import kotlinx.coroutines.withContext
import misk.annotation.ExperimentalMiskApi
import misk.mcp.internal.TestRequestMeta
import misk.mcp.protocol.RequestMeta

/**
 * Runs [block] with [meta] as the result of [misk.mcp.requestMeta], so a unit test can call a tool's `handle` directly
 * and still give it a request `_meta`.
 *
 * Inside a real MCP request, the request's own `_meta` wins.
 */
@ExperimentalMiskApi
suspend fun <T> withRequestMeta(meta: RequestMeta, block: suspend () -> T): T =
  withContext(TestRequestMeta(meta)) { block() }
