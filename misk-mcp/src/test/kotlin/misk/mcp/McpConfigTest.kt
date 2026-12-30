@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import misk.annotation.ExperimentalMiskApi
import misk.config.Config
import misk.config.MiskConfig
import misk.mcp.config.McpConfig
import misk.mcp.config.McpIconConfig
import misk.mcp.config.McpPromptConfig
import misk.mcp.config.McpResourceConfig
import misk.mcp.config.McpServerConfig
import misk.mcp.config.McpToolConfig
import org.junit.jupiter.api.io.TempDir
import wisp.deployment.TESTING

internal class McpConfigTest {
  data class TestRootConfig(val mcp: McpConfig) : Config

  @TempDir lateinit var tempDir: Path

  @Test
  fun `loads existing yaml configuration without icons`() {
    val config =
      load(
        """
      mcp:
        my_server:
          version: "1.0.0"
          prompts:
            list_changed: false
          resources:
            subscribe: true
            list_changed: false
          tools:
            list_changed: false
      """
      )

    val expected =
      McpServerConfig(
        version = "1.0.0",
        prompts = McpPromptConfig(list_changed = false),
        resources = McpResourceConfig(subscribe = true, list_changed = false),
        tools = McpToolConfig(list_changed = false),
        icons = emptyList(),
      )
    assertEquals(expected = expected, actual = config.mcp["my_server"])
  }

  @Test
  fun `loads yaml configuration with minimal and full icons`() {
    val config =
      load(
        """
      mcp:
        my_server:
          version: "1.0.0"
          icons:
            - src: "https://example.com/icon.png"
            - src: "https://example.com/icon-dark.svg"
              mime_type: "image/svg+xml"
              sizes:
                - "48x48"
                - "any"
              theme: "dark"
      """
      )

    val expectedIcons =
      listOf(
        McpIconConfig(src = "https://example.com/icon.png"),
        McpIconConfig(
          src = "https://example.com/icon-dark.svg",
          mime_type = "image/svg+xml",
          sizes = listOf("48x48", "any"),
          theme = "dark",
        ),
      )
    assertEquals(expected = McpServerConfig(version = "1.0.0", icons = expectedIcons), actual = config.mcp["my_server"])
  }

  private fun load(yaml: String): TestRootConfig {
    val file = File(tempDir.toFile(), "mcp-config-test.yaml").apply { writeText(yaml.trimIndent()) }
    return MiskConfig.load(TestRootConfig::class.java, "mcp-config-test", TESTING, listOf(file))
  }
}
