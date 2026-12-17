package misk.mcp.internal

import kotlinx.serialization.json.JsonObject
import misk.mcp.protocol.CacheScope
import misk.mcp.protocol.JSONRPCRequest

/**
 * An MCP extension that one server serves. Bind it in a multibinder under the server's qualifier.
 *
 * The server declares [id] with [settings] in the `capabilities.extensions` of `server/discover`, and serves [methods]
 * alongside the core methods. Extensions are part of MCP 2026-07-28, so legacy clients see neither: their `initialize`
 * declares no extensions, and an extension method gets `-32601` like any unknown method.
 */
internal interface McpExtension {
  val id: String
  val settings: JsonObject
  val methods: Map<String, McpMethodHandler>
}

/**
 * Answers one JSON-RPC method. A modern result carries [cacheHints], or none when the method's result isn't cacheable.
 */
internal class McpMethodHandler(val cacheHints: CacheHints? = null, val handle: suspend (JSONRPCRequest) -> JsonObject)

/** How long, and by whom, a client may cache a modern result. */
internal data class CacheHints(val ttlMs: Long, val scope: CacheScope) {
  companion object {
    val Uncached = CacheHints(ttlMs = 0, scope = CacheScope.Private)
  }
}
