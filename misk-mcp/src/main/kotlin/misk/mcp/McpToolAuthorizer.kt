package misk.mcp

import kotlin.reflect.KFunction
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi

/**
 * Decides which callers may call an MCP tool, as an [misk.ApplicationInterceptor] does for a web action.
 *
 * Bind factories with `multibind<McpToolAuthorizer.Factory>()`, typically to enforce annotations on [McpTool.handle]. A
 * caller may use a tool only if every authorizer created for it allows them. The web action hosting the MCP endpoint
 * still authorizes every request first.
 *
 * `tools/list` still lists every tool. Calling a tool the caller is not authorized for fails with a tool error.
 */
@ExperimentalMiskApi
interface McpToolAuthorizer {
  /** Decides whether [caller] may call the tool. [caller] is null if the request was not authenticated. */
  fun authorize(caller: MiskCaller?): Decision

  enum class Decision {
    ALLOW,
    DENY,
  }

  interface Factory {
    /**
     * Returns an authorizer for [tool], or null if this factory does not restrict it. [handle] is the function MCP
     * invokes for the tool: `handle(input)`, or `handle()` or `handle(input, meta)` for the bridge base classes. Called
     * once per tool, when the first server instance is created.
     */
    fun create(tool: McpTool<*>, handle: KFunction<*>): McpToolAuthorizer?
  }
}
