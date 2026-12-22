package misk.mcp.config

import misk.mcp.protocol.Icon

/** Converts [McpIconConfig] to MCP [Icon]. */
internal fun McpIconConfig.asIcon(): Icon {
  val parsedTheme =
    theme?.let { value ->
      requireNotNull(Icon.Theme.entries.find { it.name.equals(value, ignoreCase = true) }) {
        "Unknown MCP icon theme '$value': expected 'light' or 'dark'"
      }
    }
  return Icon(src = src, mimeType = mime_type, sizes = sizes.ifEmpty { null }, theme = parsedTheme)
}
