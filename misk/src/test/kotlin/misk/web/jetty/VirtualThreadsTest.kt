package misk.web.jetty

import jakarta.inject.Inject
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import misk.MiskTestingServiceModule
import misk.inject.KAbstractModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.Get
import misk.web.ResponseContentType
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.jetty.util.VirtualThreads
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
class VirtualThreadsTest {
  @MiskTestModule val module = TestModule()

  @Inject private lateinit var jetty: JettyService
  @Inject private lateinit var measuredThreadPool: MeasuredThreadPool

  private val callers = Executors.newCachedThreadPool()

  @BeforeEach
  fun setUp() {
    assumeTrue(VirtualThreads.areSupported(), "needs JDK 21+")
    BlockingAction.reset()
  }

  @AfterEach
  fun tearDown() {
    BlockingAction.release.countDown()
    callers.shutdownNow()
  }

  @Test
  fun requestsRunOnNamedVirtualThreads() {
    for (protocol in listOf(Protocol.HTTP_1_1, Protocol.H2_PRIOR_KNOWLEDGE)) {
      val client = OkHttpClient.Builder().protocols(listOf(protocol)).build()

      assertThat(get(client, "/thread")).matches("jetty-virtual-thread-\\d+ virtual=true")
    }
  }

  @Test
  fun capsRunningAndWaitingRequests() {
    val client =
      OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .retryOnConnectionFailure(false)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    val admitted = mutableListOf<Future<String>>()
    repeat(MAX_RUNNING) { i ->
      admitted += callers.submit<String> { get(client, "/block") }
      awaitUntil { BlockingAction.running.get() == i + 1 }
    }
    repeat(QUEUE_LIMIT) { i ->
      admitted += callers.submit<String> { get(client, "/block") }
      awaitUntil { measuredThreadPool.queueSize() == i + 1 }
    }

    assertThat(measuredThreadPool.activeCount()).isEqualTo(MAX_RUNNING)
    assertThat(measuredThreadPool.maxPoolSize()).isEqualTo(MAX_RUNNING)
    assertThatThrownBy { get(client, "/block") }.isInstanceOf(IOException::class.java)

    BlockingAction.release.countDown()

    assertThat(admitted.map { it.get(30, TimeUnit.SECONDS) }).containsOnly("ok")
    assertThat(BlockingAction.maxRunning.get()).isEqualTo(MAX_RUNNING)
  }

  private fun get(client: OkHttpClient, path: String): String =
    client.newCall(Request.Builder().url(jetty.httpServerUrl.resolve(path)!!).build()).execute().use {
      it.body.string()
    }

  private fun awaitUntil(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition()) {
      assertThat(System.nanoTime()).isLessThan(deadline)
      Thread.sleep(5)
    }
  }

  class ThreadAction @Inject constructor() : WebAction {
    @Get("/thread")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun thread(): String = "${Thread.currentThread().name} virtual=${VirtualThreads.isVirtualThread()}"
  }

  class BlockingAction @Inject constructor() : WebAction {
    @Get("/block")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun block(): String {
      val nowRunning = running.incrementAndGet()
      maxRunning.accumulateAndGet(nowRunning) { a, b -> maxOf(a, b) }
      try {
        release.await(30, TimeUnit.SECONDS)
      } finally {
        running.decrementAndGet()
      }
      return "ok"
    }

    companion object {
      val running = AtomicInteger()
      val maxRunning = AtomicInteger()
      @Volatile var release = CountDownLatch(1)

      fun reset() {
        running.set(0)
        maxRunning.set(0)
        release = CountDownLatch(1)
      }
    }
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(
        WebServerTestingModule(
          webConfig =
            WebServerTestingModule.TESTING_WEB_CONFIG.copy(
              use_virtual_threads = true,
              jetty_min_thread_pool_size = MAX_RUNNING,
              jetty_max_thread_pool_size = MAX_RUNNING,
              jetty_max_thread_pool_queue_size = QUEUE_LIMIT,
            )
        )
      )
      install(MiskTestingServiceModule())
      install(WebActionModule.create<ThreadAction>())
      install(WebActionModule.create<BlockingAction>())
    }
  }

  private companion object {
    const val MAX_RUNNING = 8
    const val QUEUE_LIMIT = 8
  }
}
