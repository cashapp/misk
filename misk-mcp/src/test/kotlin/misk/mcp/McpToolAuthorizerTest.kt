@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.prometheus.client.CollectorRegistry
import kotlin.reflect.KFunction
import kotlin.reflect.full.findAnnotation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.metrics.summaryCount
import misk.scope.ActionScoped

class McpToolAuthorizerTest {
  @Serializable data class Input(val target: String)

  /** A service-specific annotation, enforced through the [McpToolAuthorizer] extension point. */
  @Retention(AnnotationRetention.RUNTIME) annotation class RequiresAll(vararg val capabilities: String)

  object RequiresAllFactory : McpToolAuthorizer.Factory {
    override fun create(tool: McpTool<*>, handle: KFunction<*>): McpToolAuthorizer? {
      val required = handle.findAnnotation<RequiresAll>()?.capabilities?.toSet() ?: return null
      return object : McpToolAuthorizer {
        override fun authorize(caller: MiskCaller?) =
          if (caller != null && (caller.allowAll || caller.capabilities.containsAll(required))) {
            McpToolAuthorizer.Decision.ALLOW
          } else {
            McpToolAuthorizer.Decision.DENY
          }
      }
    }
  }

  private class PublicTool : McpToolEmptyInput() {
    override val name = "public"
    override val description = "public"

    override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  private class AllCapabilitiesTool : McpTool<Input>() {
    override val name = "all"
    override val description = "all"

    @RequiresAll(OPERATOR, AUDIT) override suspend fun handle(input: Input) = ToolResult(TextContent(input.target))
  }

  private class MetaAwareAdminTool : MetaAwareMcpTool<Input>() {
    override val name = "meta"
    override val description = "meta"

    @RequiresAll(ADMIN) override suspend fun handle(input: Input, meta: RequestMeta?) = ToolResult(TextContent("ok"))
  }

  private open class AdminTool : McpToolEmptyInput() {
    override val name = "admin"
    override val description = "admin"

    @RequiresAll(ADMIN) override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  private class InheritedAdminTool : AdminTool()

  private class OperatorOverrideTool : AdminTool() {
    @RequiresAll(OPERATOR) override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  /** A bridge outside misk-mcp, as described on [MetaAwareTool]. */
  private abstract class ExternalBridgeTool<I : Any> : McpTool<I>(), MetaAwareTool<I, McpTool.ToolResult> {
    final override suspend fun handle(input: I): ToolResult = handle(input, null)
  }

  private class ExternalBridgeAdminTool : ExternalBridgeTool<Input>() {
    override val name = "bridge"
    override val description = "bridge"

    @RequiresAll(ADMIN)
    override suspend fun handle(input: Input, meta: RequestMeta?) = handle().also { check(input.target.isNotEmpty()) }

    private fun handle() = ToolResult(TextContent("ok"))
  }

  @Test
  fun `tools are callable only by authorized callers`() = runTest {
    val tools = arrayOf(PublicTool(), AllCapabilitiesTool(), MetaAwareAdminTool())

    assertEquals(listOf("public", "all", "meta"), server(*tools, caller = null).listToolNames())
    assertEquals("ok", server(*tools, caller = null).callText("public"))
    assertEquals(DENIED, server(*tools, caller = user(OPERATOR)).callDenial("all", """{"target": "prod"}"""))
    assertEquals("prod", server(*tools, caller = user(OPERATOR, AUDIT)).callText("all", """{"target": "prod"}"""))
    assertEquals("ok", server(*tools, caller = user(ADMIN)).callText("meta", """{"target": "prod"}"""))
  }

  @Test
  fun `unauthorized calls skip decoding and record a metric`() = runTest {
    val registry = CollectorRegistry()
    val server = server(AllCapabilitiesTool(), caller = user(OPERATOR), registry = registry)

    assertEquals(DENIED, server.callDenial("all", """{"target": 42}"""))
    assertEquals(
      1.0,
      registry.summaryCount(
        "mcp_tool_handler_latency",
        "server_name" to TEST_SERVER_NAME,
        "server_version" to "1.0.0",
        "tool_name" to "all",
        "tool_outcome" to "Unauthorized",
      ),
    )
  }

  @Test
  fun `authorizers see the most-derived handle`() = runTest {
    assertEquals(
      "Not authorized to call tool admin",
      server(InheritedAdminTool(), caller = user(OPERATOR)).callDenial("admin"),
    )
    assertEquals("ok", server(InheritedAdminTool(), caller = user(ADMIN)).callText("admin"))
    assertEquals("ok", server(OperatorOverrideTool(), caller = user(OPERATOR)).callText("admin"))
  }

  @Test
  fun `authorizers see the handle MCP invokes through external bridges and next to helper overloads`() = runTest {
    val input = """{"target": "prod"}"""
    assertEquals(
      "Not authorized to call tool bridge",
      server(ExternalBridgeAdminTool(), caller = user(OPERATOR)).callDenial("bridge", input),
    )
    assertEquals("ok", server(ExternalBridgeAdminTool(), caller = user(ADMIN)).callText("bridge", input))
  }

  @Test
  fun `duplicate tool names fail when tools are authorized`() {
    assertFailsWith<IllegalStateException> { server(AdminTool(), InheritedAdminTool(), caller = null) }
  }

  @Test
  fun `unrestricted servers never resolve the caller`() = runTest {
    val caller =
      object : ActionScoped<MiskCaller?> {
        override fun get(): MiskCaller? = error("caller must not be resolved")
      }

    assertEquals(
      "ok",
      testServer(PublicTool(), factories = listOf(RequiresAllFactory), caller = caller).callText("public"),
    )
  }

  private fun server(vararg tools: McpTool<*>, caller: MiskCaller?, registry: CollectorRegistry = CollectorRegistry()) =
    testServer(*tools, factories = listOf(RequiresAllFactory), caller = ActionScoped.of(caller), registry = registry)

  private companion object {
    const val ADMIN = "admin"
    const val OPERATOR = "operator"
    const val AUDIT = "audit"
    const val DENIED = "Not authorized to call tool all"
  }
}
