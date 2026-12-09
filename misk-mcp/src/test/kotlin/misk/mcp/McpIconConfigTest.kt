@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import io.modelcontextprotocol.kotlin.sdk.types.Icon
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import misk.annotation.ExperimentalMiskApi
import misk.mcp.config.McpIconConfig
import misk.mcp.config.asIcon

internal class McpIconConfigTest {
  @Test
  fun `asIcon maps minimal and full icon configuration`() {
    val minimal = McpIconConfig(src = "https://example.com/icon.png")
    assertEquals(expected = Icon(src = "https://example.com/icon.png"), actual = minimal.asIcon())
    assertEquals(expected = setOf("src"), actual = McpJson.encodeToJsonElement(minimal.asIcon()).jsonObject.keys)
    assertEquals(
      expected = setOf("name", "version"),
      actual = McpJson.encodeToJsonElement(Implementation(name = "test", version = "1.0.0")).jsonObject.keys,
    )

    val full =
      McpIconConfig(
        src = "https://example.com/icon-light.svg",
        mime_type = "image/svg+xml",
        sizes = listOf("any"),
        theme = "light",
      )
    val expectedFull =
      Icon(
        src = "https://example.com/icon-light.svg",
        mimeType = "image/svg+xml",
        sizes = listOf("any"),
        theme = Icon.Theme.Light,
      )
    assertEquals(expected = expectedFull, actual = full.asIcon())

    val dark = McpIconConfig(src = "https://example.com/icon-dark.png", theme = "DARK")
    assertEquals(expected = Icon.Theme.Dark, actual = dark.asIcon().theme)
  }

  @Test
  fun `asIcon rejects unknown icon theme`() {
    val invalid = McpIconConfig(src = "https://example.com/icon.png", theme = "sepia")
    val exception = assertFailsWith<IllegalArgumentException> { invalid.asIcon() }
    assertEquals("Unknown MCP icon theme 'sepia': expected 'light' or 'dark'", exception.message)
  }
}
