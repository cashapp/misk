@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.google.inject.Module
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import misk.MiskTestingServiceModule
import misk.annotation.ExperimentalMiskApi
import misk.inject.KAbstractModule
import misk.mcp.action.McpPost
import misk.mcp.action.McpStreamManager
import misk.mcp.action.handleMessage
import misk.mcp.config.McpConfig
import misk.mcp.config.McpServerConfig
import misk.mcp.protocol.JSONRPCMessage
import misk.mcp.protocol.JSONRPCRequest
import misk.mcp.protocol.McpMethod
import misk.mcp.protocol.TextContent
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
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test

/** Concurrent requests to one server run concurrently, without blocking the caller's thread, and can be cancelled. */
@MiskTest(startService = true)
internal class McpConcurrencyTest {
  @MiskTestModule
  val module: Module =
    object : KAbstractModule() {
      override fun configure() {
        install(McpServerModule.create(SERVER, McpConfig(mapOf(SERVER to McpServerConfig(version = "1.0.0")))))
        install(McpToolModule.create<RendezvousTool>())
        install(McpToolModule.create<BarrierTool>())
        install(McpToolModule.create<HangingTool>())
        install(McpToolModule.create<TimeoutTool>())
        install(WebActionModule.create<ConcurrencyAction>())
        install(WebServerTestingModule())
        install(MiskTestingServiceModule())
      }
    }

  @Inject lateinit var jettyService: JettyService
  @Inject lateinit var server: MiskMcpServer
  @Inject lateinit var signals: Signals

  private val okHttpClient =
    OkHttpClient.Builder().dispatcher(Dispatcher().apply { maxRequestsPerHost = CONCURRENT_REQUESTS }).build()

  @Test
  fun `requests to one server aren't serialized, so one can wait on another`() =
    runTest(timeout = 10.seconds) {
      val waiter = async { client().callTool("rendezvous", mapOf("role" to "wait")) }
      val releaser = async { client().callTool("rendezvous", mapOf("role" to "release")) }

      assertEquals(listOf("wait", "release"), listOf(waiter, releaser).awaitAll().map { it.text() })
    }

  @Test
  fun `concurrent requests on a single-threaded dispatcher all complete`() =
    runTest(timeout = 10.seconds) {
      val client = client(singleThreaded = true)

      val results = List(CONCURRENT_REQUESTS) { async { client.callTool("barrier") } }.awaitAll()

      assertEquals(List(CONCURRENT_REQUESTS) { "released" }, results.map { it.text() })
    }

  @Test
  fun `cancelling a request cancels its handler and runs its finally`() = runTest {
    val request = JSONRPCRequest(method = McpMethod.TOOLS_CALL, params = buildJsonObject { put("name", "hanging") })
    var response: JSONRPCMessage? = null

    val call = launch { response = server.dispatcher.respond(request) }
    signals.hangingStarted.await()
    call.cancelAndJoin()

    assertTrue(signals.hangingFinished.isCompleted)
    assertNull(response)
  }

  @Test
  fun `a handler's own timeout fails the call, and doesn't cancel the request`() =
    runTest(timeout = 10.seconds) {
      val result = client().callTool("timeout")

      assertEquals(true, result.isError)
      assertTrue(result.text().startsWith("Error executing tool timeout"), result.text())
    }

  private fun client(singleThreaded: Boolean = false) =
    McpTestClient(okHttpClient, jettyService.httpServerUrl.resolve(if (singleThreaded) "/mcp?single" else "/mcp")!!)

  private fun misk.mcp.protocol.CallToolResult.text() = (content.single() as TextContent).text

  @Singleton
  class Signals @Inject constructor() {
    val waiterArrived = CompletableDeferred<Unit>()
    val released = CompletableDeferred<Unit>()
    val barrierArrivals = AtomicInteger()
    val barrier = CompletableDeferred<Unit>()
    val hangingStarted = CompletableDeferred<Unit>()
    val hangingFinished = CompletableDeferred<Unit>()
  }

  @Serializable data class RendezvousInput(val role: String)

  /** Deadlocks if requests run one at a time, in either order. */
  class RendezvousTool @Inject constructor(private val signals: Signals) : McpTool<RendezvousInput>() {
    override val name = "rendezvous"
    override val description = "The waiter waits for the releaser, which waits for the waiter to arrive"

    override suspend fun handle(input: RendezvousInput): ToolResult {
      when (input.role) {
        "wait" -> {
          signals.waiterArrived.complete(Unit)
          signals.released.await()
        }
        else -> {
          signals.waiterArrived.await()
          signals.released.complete(Unit)
        }
      }
      return ToolResult(TextContent(input.role))
    }
  }

  /** Returns only once every concurrent request has arrived. */
  class BarrierTool @Inject constructor(private val signals: Signals) : McpToolEmptyInput() {
    override val name = "barrier"
    override val description = "Waits for all concurrent requests to arrive"

    override suspend fun handle(): ToolResult {
      if (signals.barrierArrivals.incrementAndGet() == CONCURRENT_REQUESTS) signals.barrier.complete(Unit)
      signals.barrier.await()
      return ToolResult(TextContent("released"))
    }
  }

  class HangingTool @Inject constructor(private val signals: Signals) : McpToolEmptyInput() {
    override val name = "hanging"
    override val description = "Suspends until cancelled"

    override suspend fun handle(): ToolResult {
      signals.hangingStarted.complete(Unit)
      try {
        awaitCancellation()
      } finally {
        signals.hangingFinished.complete(Unit)
      }
    }
  }

  class TimeoutTool @Inject constructor() : McpToolEmptyInput() {
    override val name = "timeout"
    override val description = "Times out waiting for a downstream call"

    override suspend fun handle(): ToolResult = withTimeout(10.milliseconds) { awaitCancellation() }
  }

  class ConcurrencyAction
  @Inject
  constructor(private val mcpStreamManager: McpStreamManager, private val httpCall: ActionScoped<HttpCall>) :
    WebAction {
    @McpPost
    suspend fun post(@RequestBody message: JSONRPCMessage, sendChannel: SendChannel<ServerSentEvent>) {
      val handle = suspend { mcpStreamManager.withSseChannel(sendChannel) { handleMessage(message) } }
      if (httpCall.get().url.queryParameter("single") != null) withContext(singleThread) { handle() } else handle()
    }
  }

  companion object {
    const val SERVER = "concurrency"
    const val CONCURRENT_REQUESTS = 20

    /** One thread for every request's handler: a handler that blocks it stops all the others. */
    val singleThread = Executors.newSingleThreadExecutor { Thread(it, "mcp-single") }.asCoroutineDispatcher()

    @JvmStatic @AfterAll fun closeSingleThread() = singleThread.close()
  }
}
