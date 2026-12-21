package misk.mcp.internal

import misk.annotation.ExperimentalMiskApi
import misk.mcp.McpTool
import misk.mcp.McpToolAuthorizer

/**
 * The [McpToolAuthorizer]s for each tool of a server. Created once, when the first server is created, and shared by the
 * servers created for later requests.
 */
@OptIn(ExperimentalMiskApi::class)
internal class McpToolAuthorizers private constructor(private val byToolName: Map<String, List<McpToolAuthorizer>>) {
  val hasRestrictedTools: Boolean = byToolName.values.any { it.isNotEmpty() }

  fun forTool(toolName: String): List<McpToolAuthorizer> = byToolName[toolName].orEmpty()

  companion object {
    val NONE = McpToolAuthorizers(emptyMap())

    fun create(tools: Collection<McpTool<*>>, factories: Collection<McpToolAuthorizer.Factory>): McpToolAuthorizers {
      if (factories.isEmpty()) return NONE
      val duplicates = tools.groupBy { it.name }.filterValues { it.size > 1 }.keys
      check(duplicates.isEmpty()) { "MCP tool names must be unique, but these are not: $duplicates" }
      return McpToolAuthorizers(
        tools.associate { tool ->
          val handle = McpToolEntryPoint.of(tool::class)
          tool.name to factories.mapNotNull { it.create(tool, handle) }
        }
      )
    }
  }
}
