@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.google.inject.Module
import jakarta.inject.Inject
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import misk.annotation.ExperimentalMiskApi
import misk.mcp.McpProtocolTest.Companion.mcpTestModule
import misk.mcp.protocol.LATEST_LEGACY_PROTOCOL_VERSION
import misk.mcp.protocol.RequestMeta
import misk.mcp.protocol.TextContent
import misk.mcp.testing.McpTestClient
import misk.mcp.testing.withRequestMeta
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.jetty.JettyService
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class McpRequestMetaTest {
  @MiskTestModule
  val module: Module =
    mcpTestModule(
      McpToolModule.create<TraceIdTool>(),
      McpToolModule.create<StructuredTraceIdTool>(),
      McpToolModule.create<OverridingTraceIdTool>(),
    )

  @Inject lateinit var jettyService: JettyService

  private val url by lazy { jettyService.httpServerUrl.resolve("/mcp")!! }
  private val clients by lazy {
    listOf(McpTestClient(OkHttpClient(), url), McpTestClient(OkHttpClient(), url, LATEST_LEGACY_PROTOCOL_VERSION))
  }

  @Test
  fun `a tool reads the request's _meta, in both eras`() = runTest {
    for (client in clients) {
      val result = client.callTool("trace-id", meta = mapOf("traceId" to "t-1"))

      assertEquals("t-1", (result.content.single() as TextContent).text)
    }
  }

  @Test
  fun `a structured tool reads the request's _meta`() = runTest {
    for (client in clients) {
      val result = client.callTool("structured-trace-id", meta = mapOf("traceId" to "t-2"))

      assertEquals(TraceId("t-2"), result.structuredContent!!.decode<TraceId>())
    }
  }

  @Test fun `requestMeta is null outside a handler`() = runTest { assertNull(requestMeta()) }

  @Test
  fun `withRequestMeta gives a directly called tool its _meta`() = runTest {
    val result = withRequestMeta(traceIdMeta("t-3")) { TraceIdTool().handle() } as McpTool.PromptToolResult

    assertEquals("t-3", (result.result.single() as TextContent).text)
    assertNull(requestMeta())
  }

  @Test
  fun `a real request's _meta wins over withRequestMeta`() = runTest {
    val result = clients.first().callTool("overriding-trace-id", meta = mapOf("traceId" to "t-4"))

    assertEquals("t-4", (result.content.single() as TextContent).text)
  }

  @Serializable data class TraceId(val traceId: String?)

  class TraceIdTool @Inject constructor() : McpToolEmptyInput() {
    override val name = "trace-id"
    override val description = "Returns the request's _meta.traceId"

    override suspend fun handle(): ToolResult = ToolResult(TextContent(traceId().toString()))
  }

  class StructuredTraceIdTool @Inject constructor() : StructuredMcpToolEmptyInput<TraceId>() {
    override val name = "structured-trace-id"
    override val description = "Returns the request's _meta.traceId as structured content"

    override suspend fun handle(): ToolResult = ToolResult(TraceId(traceId()))
  }

  class OverridingTraceIdTool @Inject constructor() : McpToolEmptyInput() {
    override val name = "overriding-trace-id"
    override val description = "Returns the request's _meta.traceId from inside withRequestMeta"

    override suspend fun handle(): ToolResult =
      withRequestMeta(traceIdMeta("ignored")) { ToolResult(TextContent(traceId().toString())) }
  }
}

private fun traceIdMeta(traceId: String) = RequestMeta(buildJsonObject { put("traceId", traceId) })

private suspend fun traceId(): String? = requestMeta()?.json?.get("traceId")?.jsonPrimitive?.content
