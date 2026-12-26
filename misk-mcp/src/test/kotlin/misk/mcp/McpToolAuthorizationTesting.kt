@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import io.prometheus.client.CollectorRegistry
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.mcp.config.McpServerConfig
import misk.mcp.internal.McpToolAuthorizers
import misk.mcp.protocol.CallToolResult
import misk.mcp.protocol.JSONRPCRequest
import misk.mcp.protocol.JSONRPCResponse
import misk.mcp.protocol.ListToolsResult
import misk.mcp.protocol.McpMethod
import misk.mcp.protocol.RequestId
import misk.mcp.protocol.TextContent
import misk.metrics.v2.Metrics
import misk.scope.ActionScoped

internal const val TEST_SERVER_NAME = "authorization-test"

internal fun testServer(
  vararg tools: McpTool<*>,
  factories: List<McpToolAuthorizer.Factory>,
  caller: ActionScoped<MiskCaller?>,
  registry: CollectorRegistry = CollectorRegistry(),
) =
  MiskMcpServer(
    name = TEST_SERVER_NAME,
    version = "1.0.0",
    config = McpServerConfig(version = "1.0.0"),
    tools = tools.toCollection(LinkedHashSet()),
    resources = emptySet(),
    resourceTemplates = emptySet(),
    prompts = emptySet(),
    completionProviders = emptySet(),
    mcpMetrics = McpMetrics(Metrics.factory(registry)),
    caller = caller,
    toolAuthorizers = McpToolAuthorizers.create(tools.toList(), factories),
  )

internal fun user(vararg capabilities: String) = MiskCaller(user = "alice", capabilities = capabilities.toSet())

internal suspend fun MiskMcpServer.listToolNames(): List<String> =
  McpJson.decodeFromJsonElement(ListToolsResult.serializer(), result(McpMethod.TOOLS_LIST)).tools.map { it.name }

internal suspend fun MiskMcpServer.callTool(name: String, arguments: String = "{}"): CallToolResult {
  val params = buildJsonObject {
    put("name", name)
    put("arguments", McpJson.parseToJsonElement(arguments))
  }
  return McpJson.decodeFromJsonElement(CallToolResult.serializer(), result(McpMethod.TOOLS_CALL, params))
}

internal suspend fun MiskMcpServer.callText(name: String, arguments: String = "{}"): String {
  val result = callTool(name, arguments)
  assertEquals(false, result.isError ?: false, result.toString())
  return (result.content.single() as TextContent).text
}

internal suspend fun MiskMcpServer.callDenial(name: String, arguments: String = "{}"): String {
  val result = callTool(name, arguments)
  assertEquals(true, result.isError, result.toString())
  return (result.content.single() as TextContent).text
}

private suspend fun MiskMcpServer.result(method: String, params: JsonObject? = null): JsonObject =
  (dispatcher.respond(JSONRPCRequest(id = RequestId(1), method = method, params = params)) as JSONRPCResponse).result
