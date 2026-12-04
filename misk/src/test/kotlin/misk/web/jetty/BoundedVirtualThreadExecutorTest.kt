package misk.web.jetty

import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.jetty.util.VirtualThreads
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BoundedVirtualThreadExecutorTest {
  private val threads = CopyOnWriteArrayList<Thread>()
  private val uncaughtExceptions = CopyOnWriteArrayList<Throwable>()
  private val executors = mutableListOf<ExecutorService>()

  private val threadFactory = ThreadFactory { runnable ->
    Thread(runnable).apply {
      isDaemon = true
      setUncaughtExceptionHandler { _, e -> uncaughtExceptions += e }
      threads += this
    }
  }

  @BeforeEach
  fun requireVirtualThreads() {
    assumeTrue(VirtualThreads.areSupported(), "needs JDK 21+")
  }

  @AfterEach
  fun tearDown() {
    for (executor in executors) {
      executor.shutdownNow()
      assertThat(executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
    }
  }

  @Test
  fun runsUpToMaxRunningQueuesUpToQueueLimitThenRejects() {
    val executor = newExecutor(maxRunning = 2, queueLimit = 3)

    repeat(2) {
      val running = List(2) { startBlockingTask(executor) }
      val queued = List(3) { BlockingTask().also(executor::execute) }
      awaitQueuedTaskCount(executor, 3)

      assertThat(executor.activeCount).isEqualTo(2)
      assertThatThrownBy { executor.execute {} }.isInstanceOf(RejectedExecutionException::class.java)
      assertThat(queued).noneMatch { it.hasStarted() }

      (running + queued).forEach { it.release() }
      joinThreads()

      assertThat(running + queued).allMatch { it.runs.get() == 1 }
    }

    assertThat(threads).hasSize(10).doesNotHaveDuplicates()
    assertIdle(executor)
  }

  @Test
  fun failedThreadStartsAndThrowingTasksReleaseTheirPermits() {
    val factoryFailure = IllegalStateException("thread factory failed")
    val factoryCalls = AtomicInteger()
    val executor =
      newExecutor(
        object : ThreadFactory {
          override fun newThread(runnable: Runnable): Thread? =
            when (factoryCalls.incrementAndGet()) {
              1 -> null
              2 -> throw factoryFailure
              else -> threadFactory.newThread(runnable)
            }
        },
        maxRunning = 1,
        queueLimit = 0,
      )

    assertThatThrownBy { executor.execute {} }.isInstanceOf(RejectedExecutionException::class.java)
    assertThatThrownBy { executor.execute {} }.isSameAs(factoryFailure)
    assertIdle(executor)

    val taskFailure = IllegalStateException("task failed")
    executor.execute { throw taskFailure }
    joinThreads()

    assertThat(uncaughtExceptions).containsExactly(taskFailure)
    assertIdle(executor)
    executor.submit(Callable {}).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
  }

  @Test
  fun shutdownNowInterruptsRunningTasksAndWaitingTasksNeverRun() {
    val executor = newExecutor(maxRunning = 1, queueLimit = 2)
    val running = startBlockingTask(executor)
    val queued = BlockingTask().also(executor::execute)
    val queuedFuture = executor.submit(Callable {})
    awaitQueuedTaskCount(executor, 2)

    assertThat(executor.shutdownNow()).isEmpty()
    running.release()

    assertThatThrownBy { queuedFuture.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
      .isInstanceOf(CancellationException::class.java)
    assertThat(executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
    assertThat(running.interrupted).isTrue()
    assertThat(queued.runs.get()).isZero()
    assertThatThrownBy { executor.execute {} }.isInstanceOf(RejectedExecutionException::class.java)
    assertIdle(executor)
  }

  @Test
  fun runsTasksOnNamedVirtualThreadsAndReportsQueueWait() {
    val queueWaits = CopyOnWriteArrayList<Duration>()
    val executor = BoundedVirtualThreadExecutor("test-virtual-", 1, 1) { queueWaits += it }
    executors += executor

    val running = BlockingTask().also(executor::execute)
    running.awaitStarted()
    val threadNames = CopyOnWriteArrayList<String>()
    val queued =
      executor.submit(Callable { threadNames += "${Thread.currentThread().name} ${VirtualThreads.isVirtualThread()}" })
    awaitQueuedTaskCount(executor, 1)
    Thread.sleep(20)
    running.release()
    queued.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

    assertThat(threadNames).containsExactly("test-virtual-1 true")
    assertThat(queueWaits).hasSize(2)
    assertThat(queueWaits[1]).isGreaterThanOrEqualTo(Duration.ofMillis(20))
  }

  private fun newExecutor(
    factory: ThreadFactory = threadFactory,
    maxRunning: Int,
    queueLimit: Int,
  ): BoundedVirtualThreadExecutor =
    BoundedVirtualThreadExecutor(factory, maxRunning, queueLimit) {}.also { executors += it }

  private fun startBlockingTask(executor: BoundedVirtualThreadExecutor): BlockingTask =
    BlockingTask().also {
      executor.execute(it)
      it.awaitStarted()
    }

  private fun awaitQueuedTaskCount(executor: BoundedVirtualThreadExecutor, count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
    while (executor.queuedTaskCount != count) {
      assertThat(System.nanoTime()).isLessThan(deadline)
      Thread.yield()
    }
  }

  private fun joinThreads() {
    for (thread in threads) {
      thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
      assertThat(thread.isAlive).isFalse()
    }
  }

  private fun assertIdle(executor: BoundedVirtualThreadExecutor) {
    assertThat(executor.activeCount).isZero()
    assertThat(executor.queuedTaskCount).isZero()
  }

  private class BlockingTask : Runnable {
    private val started = CountDownLatch(1)
    private val released = CountDownLatch(1)
    val runs = AtomicInteger()
    @Volatile var interrupted = false

    override fun run() {
      runs.incrementAndGet()
      started.countDown()
      var wasInterrupted = false
      while (true) {
        try {
          released.await()
          break
        } catch (_: InterruptedException) {
          wasInterrupted = true
        }
      }
      interrupted = wasInterrupted || Thread.currentThread().isInterrupted
    }

    fun awaitStarted() {
      assertThat(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
    }

    fun hasStarted() = started.count == 0L

    fun release() = released.countDown()
  }

  private companion object {
    const val TIMEOUT_SECONDS = 10L
  }
}
