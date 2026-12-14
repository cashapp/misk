@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.prometheus.client.CollectorRegistry
import kotlin.test.assertEquals
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.mcp.config.McpServerConfig
import misk.mcp.internal.McpToolAuthorizers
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
    mcpMetrics = McpMetrics(Metrics.factory(registry)),
    caller = caller,
    toolAuthorizers = McpToolAuthorizers.create(tools.toList(), factories),
  )

internal fun user(vararg capabilities: String) = MiskCaller(user = "alice", capabilities = capabilities.toSet())

internal suspend fun MiskMcpServer.listToolNames(): List<String> =
  (exchange("""{"jsonrpc": "2.0", "id": 1, "method": "tools/list"}""") as JSONRPCResponse)
    .result
    .let { it as ListToolsResult }
    .tools
    .map { it.name }

internal suspend fun MiskMcpServer.callTool(name: String, arguments: String = "{}"): CallToolResult =
  (exchange(callRequest(name, arguments)) as JSONRPCResponse).result as CallToolResult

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

private fun callRequest(name: String, arguments: String) =
  """{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "$name", "arguments": $arguments}}"""

private suspend fun MiskMcpServer.exchange(request: String): JSONRPCMessage {
  val transport = InMemoryTransport()
  val session = createSession(transport)
  try {
    return transport.receive(McpJson.decodeFromString<JSONRPCMessage>(request))
  } finally {
    session.close()
  }
}

private class InMemoryTransport : AbstractTransport() {
  private val responses = mutableListOf<JSONRPCMessage>()

  override suspend fun start() = Unit

  override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
    responses += message
  }

  override suspend fun close() = invokeOnCloseCallback()

  suspend fun receive(request: JSONRPCMessage): JSONRPCMessage {
    _onMessage(request)
    return responses.single { it is JSONRPCResponse || it is JSONRPCError }
  }
}
