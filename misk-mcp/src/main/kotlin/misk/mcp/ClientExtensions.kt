package misk.mcp

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import misk.annotation.ExperimentalMiskApi
import misk.mcp.internal.McpRequestContext
import misk.mcp.protocol.McpException
import misk.mcp.protocol.RPCError

/**
 * Returns the settings the client declared for the extension [id], or fails the request with a -32021 error that tells
 * the client it needs the extension. Call it from a tool, prompt or resource handler before using the extension.
 *
 * A 2026-07-28 client declares its extensions in every request's `_meta.clientCapabilities`. An older client declares
 * them only in `initialize`, which the stateless server doesn't keep, so this always fails for it.
 */
@ExperimentalMiskApi
suspend fun requireClientExtension(id: String): JsonObject {
  val context =
    currentCoroutineContext()[McpRequestContext] ?: error("requireClientExtension() must be called from an MCP handler")
  return context.meta?.clientCapabilities?.extensions?.get(id)
    ?: throw McpException(
      code = RPCError.ErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY,
      message = "The client must support the $id extension",
      data =
        buildJsonObject {
          putJsonObject("requiredCapabilities") { putJsonObject("extensions") { putJsonObject(id) {} } }
        },
    )
}
