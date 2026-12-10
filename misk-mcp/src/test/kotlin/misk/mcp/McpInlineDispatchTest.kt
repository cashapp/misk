@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.google.inject.Module
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.util.concurrent.Executors
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import misk.MiskTestingServiceModule
import misk.annotation.ExperimentalMiskApi
import misk.inject.KAbstractModule
import misk.mcp.action.McpPost
import misk.mcp.action.McpStreamManager
import misk.mcp.action.handleMessage
import misk.mcp.config.McpConfig
import misk.mcp.config.McpServerConfig
import misk.mcp.protocol.CallToolResult
import misk.mcp.protocol.GetPromptRequest
import misk.mcp.protocol.GetPromptRequestParams
import misk.mcp.protocol.GetPromptResult
import misk.mcp.protocol.JSONRPCMessage
import misk.mcp.protocol.JSONRPCRequest
import misk.mcp.protocol.JSONRPCResponse
import misk.mcp.protocol.McpMethod
import misk.mcp.protocol.PromptArgument
import misk.mcp.protocol.ReadResourceRequest
import misk.mcp.protocol.ReadResourceRequestParams
import misk.mcp.protocol.ReadResourceResult
import misk.mcp.protocol.RequestId
import misk.mcp.protocol.TextContent
import misk.mcp.protocol.TextResourceContents
import misk.mcp.testing.McpTestClient
import misk.scope.ActionScoped
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.HttpCall
import misk.web.RequestBody
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.actions.WebAction
import misk.web.jetty.JettyService
import misk.web.sse.ServerSentEvent
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.slf4j.MDC

/**
 * Handlers must run inline on the web action's coroutine, on the dispatcher it chose. Moving them to a detached scope
 * or another dispatcher breaks these tests.
 */
@MiskTest(startService = true)
internal class McpInlineDispatchTest {
  @MiskTestModule
  val module: Module =
    object : KAbstractModule() {
      override fun configure() {
        install(McpServerModule.create("inline", McpConfig(mapOf("inline" to McpServerConfig(version = "1.0.0")))))
        install(McpToolModule.create<ContextTool>())
        install(McpToolModule.create<DispatcherTool>())
        install(McpPromptModule.create<ContextPrompt>())
        install(McpResourceModule.create<ContextResource>())
        install(WebActionModule.create<ContextAction>())
        install(WebServerTestingModule())
        install(MiskTestingServiceModule())
      }
    }

  @Inject lateinit var jettyService: JettyService
  @Inject lateinit var recorder: Recorder

  @Test
  fun `tools see the action's scope and context, and handleMessage waits for them`() = runTest {
    val client = McpTestClient(OkHttpClient(), jettyService.httpServerUrl.resolve("/mcp")!!)
    val request =
      JSONRPCRequest(
        id = RequestId(1),
        method = McpMethod.TOOLS_CALL,
        params =
          buildJsonObject {
            put("name", "context")
            putJsonObject("arguments") {}
          },
      )

    val response = client.send(request, mapOf("X-Caller" to "caller"))

    val result = McpJson.decodeFromJsonElement(CallToolResult.serializer(), (response.reply as JSONRPCResponse).result)
    assertEquals("caller/from-action", (result.content.single() as TextContent).text)
    assertEquals(true, recorder.toolFinishedBeforeReturn)
  }

  @Test
  fun `tools, prompts and resources keep the action's dispatcher, scope and context across suspensions`() = runTest {
    val client = McpTestClient(OkHttpClient(), jettyService.httpServerUrl.resolve("/mcp")!!)

    val tool = client.callTool("dispatcher").content.single() as TextContent
    val prompt = client.getPrompt(GetPromptRequest(GetPromptRequestParams(name = "dispatcher")))
    val resource = client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri = "test://dispatcher")))

    val expected = "element=from-action dispatcher=caller thread=caller scope=/mcp mdc=from-action"
    assertEquals(expected, tool.text)
    assertEquals(expected, prompt.description)
    assertEquals(expected, (resource.contents.single() as TextResourceContents).text)
  }

  data class ActionElement(val value: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActionElement>
  }

  @Singleton
  class Recorder @Inject constructor() {
    @Volatile var toolFinished = false
    @Volatile var toolFinishedBeforeReturn: Boolean? = null
  }

  class ContextTool @Inject constructor(private val httpCall: ActionScoped<HttpCall>, private val recorder: Recorder) :
    McpToolEmptyInput() {
    override val name = "context"
    override val description = "Reports the caller header and the action's coroutine context element"

    override suspend fun handle(): ToolResult {
      val caller = httpCall.get().requestHeaders["X-Caller"]
      val element = currentCoroutineContext()[ActionElement]?.value
      delay(100)
      recorder.toolFinished = true
      return ToolResult(TextContent("$caller/$element"))
    }
  }

  class DispatcherTool @Inject constructor(private val httpCall: ActionScoped<HttpCall>) : McpToolEmptyInput() {
    override val name = "dispatcher"
    override val description = "Reports the coroutine context it runs in"

    override suspend fun handle(): ToolResult = ToolResult(TextContent(observedContext(httpCall)))
  }

  class ContextPrompt @Inject constructor(private val httpCall: ActionScoped<HttpCall>) : McpPrompt {
    override val name = "dispatcher"
    override val description = "Reports the coroutine context it runs in"
    override val arguments = emptyList<PromptArgument>()

    override suspend fun handler(request: GetPromptRequest) =
      GetPromptResult(messages = emptyList(), description = observedContext(httpCall))
  }

  class ContextResource @Inject constructor(private val httpCall: ActionScoped<HttpCall>) : McpResource {
    override val uri = "test://dispatcher"
    override val name = "dispatcher"
    override val description = "Reports the coroutine context it runs in"

    override suspend fun handler(request: ReadResourceRequest) =
      ReadResourceResult(contents = listOf(TextResourceContents(text = observedContext(httpCall), uri = uri)))
  }

  class ContextAction
  @Inject
  constructor(private val mcpStreamManager: McpStreamManager, private val recorder: Recorder) : WebAction {
    @McpPost
    suspend fun post(@RequestBody message: JSONRPCMessage, sendChannel: SendChannel<ServerSentEvent>) {
      val mdc = MDCContext(MDC.getCopyOfContextMap().orEmpty() + (MDC_KEY to "from-action"))
      withContext(callerDispatcher + ActionElement("from-action") + mdc) {
        mcpStreamManager.withSseChannel(sendChannel) { handleMessage(message) }
      }
      recorder.toolFinishedBeforeReturn = recorder.toolFinished
    }
  }

  companion object {
    const val CALLER_THREAD = "mcp-caller"
    const val MDC_KEY = "mcp-test"
    val callerDispatcher = Executors.newSingleThreadExecutor { Thread(it, CALLER_THREAD) }.asCoroutineDispatcher()

    @JvmStatic @AfterAll fun closeCallerDispatcher() = callerDispatcher.close()

    /** Reports the context after a suspension, which resumes the handler, maybe on another thread. */
    suspend fun observedContext(httpCall: ActionScoped<HttpCall>): String {
      delay(10)
      val context = currentCoroutineContext()
      val dispatcher = if (context[ContinuationInterceptor] === callerDispatcher) "caller" else "other"
      // Debug builds append the coroutine name to the thread name
      val thread = if (Thread.currentThread().name.startsWith(CALLER_THREAD)) "caller" else "other"
      return "element=${context[ActionElement]?.value} dispatcher=$dispatcher thread=$thread " +
        "scope=${httpCall.get().url.encodedPath} mdc=${MDC.get(MDC_KEY)}"
    }
  }
}
