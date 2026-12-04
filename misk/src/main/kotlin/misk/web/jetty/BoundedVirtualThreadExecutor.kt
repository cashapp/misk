package misk.web.jetty

import java.lang.reflect.InvocationTargetException
import java.time.Duration
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RunnableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import misk.logging.getLogger

/**
 * An [ExecutorService] that starts a new virtual thread for each task and never pools or reuses threads, as JEP 444
 * advises. At most [maxRunning] tasks run at once and at most [queueLimit] more wait on their own threads for a turn;
 * the rest are rejected with [RejectedExecutionException]. [onQueueWait] receives how long each task waited before it
 * started.
 *
 * [shutdownNow] interrupts every task's thread and returns an empty list, and no waiting task runs after it: futures
 * this executor created are cancelled; other waiting tasks are dropped.
 */
internal class BoundedVirtualThreadExecutor(
  threadFactory: ThreadFactory,
  val maxRunning: Int,
  private val queueLimit: Int,
  private val onQueueWait: (Duration) -> Unit,
) : AbstractExecutorService() {
  constructor(
    namePrefix: String,
    maxRunning: Int,
    queueLimit: Int,
    onQueueWait: (Duration) -> Unit,
  ) : this(newVirtualThreadFactory(namePrefix), maxRunning, queueLimit, onQueueWait)

  private val threadPerTaskExecutor: ExecutorService
  private val admissionPermits: Semaphore
  private val runningPermits: Semaphore
  @Volatile private var stopped = false

  init {
    require(maxRunning > 0) { "maxRunning must be positive: $maxRunning" }
    require(queueLimit >= 0) { "queueLimit must not be negative: $queueLimit" }
    require(queueLimit <= Int.MAX_VALUE - maxRunning) {
      "maxRunning + queueLimit must fit in an int: $maxRunning + $queueLimit"
    }

    threadPerTaskExecutor = newThreadPerTaskExecutor(threadFactory)
    admissionPermits = Semaphore(maxRunning + queueLimit)
    runningPermits = Semaphore(maxRunning, true)
  }

  val activeCount: Int
    get() = maxRunning - runningPermits.availablePermits()

  val queuedTaskCount: Int
    get() {
      val admittedTasks = maxRunning + queueLimit - admissionPermits.availablePermits()
      return maxOf(0, admittedTasks - activeCount)
    }

  override fun execute(command: Runnable) {
    if (isShutdown() || !admissionPermits.tryAcquire()) {
      throw reject(command, cause = null)
    }

    var started = false
    try {
      threadPerTaskExecutor.execute(Task(command, System.nanoTime()))
      started = true
    } catch (e: RejectedExecutionException) {
      throw reject(command, e)
    } finally {
      if (!started) {
        admissionPermits.release()
      }
    }
  }

  private fun reject(command: Runnable, cause: Throwable?) =
    RejectedExecutionException("Task $command rejected from $this", cause)

  override fun <T> newTaskFor(runnable: Runnable, value: T): RunnableFuture<T> = OwnedFutureTask(runnable, value)

  override fun <T> newTaskFor(callable: Callable<T>): RunnableFuture<T> = OwnedFutureTask(callable)

  private class OwnedFutureTask<T> : FutureTask<T> {
    constructor(runnable: Runnable, value: T) : super(runnable, value)

    constructor(callable: Callable<T>) : super(callable)
  }

  private inner class Task(private val command: Runnable, private val submittedNanos: Long) : Runnable {
    override fun run() {
      try {
        runningPermits.acquire()
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        try {
          discard(command)
        } finally {
          admissionPermits.release()
        }
        return
      }

      try {
        if (stopped) {
          discard(command)
          return
        }

        recordQueueWait(Duration.ofNanos(System.nanoTime() - submittedNanos))
        command.run()
      } finally {
        runningPermits.release()
        admissionPermits.release()
      }
    }
  }

  // A metrics failure must not keep a request from running.
  private fun recordQueueWait(queueWait: Duration) {
    try {
      onQueueWait(queueWait)
    } catch (e: RuntimeException) {
      logger.warn(e) { "Recording queue wait failed" }
    }
  }

  override fun shutdownNow(): List<Runnable> {
    stopped = true

    val waitingTasks = queuedTaskCount
    if (waitingTasks > 0) {
      logger.warn {
        "shutdownNow: $waitingTasks waiting tasks won't run. Futures this executor created are cancelled; " +
          "other waiting tasks are dropped"
      }
    }

    threadPerTaskExecutor.shutdownNow()
    return emptyList()
  }

  override fun shutdown() = threadPerTaskExecutor.shutdown()

  override fun isShutdown(): Boolean = threadPerTaskExecutor.isShutdown

  override fun isTerminated(): Boolean = threadPerTaskExecutor.isTerminated

  override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean =
    threadPerTaskExecutor.awaitTermination(timeout, unit)

  override fun toString(): String =
    "BoundedVirtualThreadExecutor{shutdown=${isShutdown()}, maxRunning=$maxRunning, active=$activeCount, " +
      "queued=$queuedTaskCount}"

  companion object {
    private val logger = getLogger<BoundedVirtualThreadExecutor>()

    private fun discard(command: Runnable) {
      if (command is OwnedFutureTask<*>) {
        command.cancel(false)
      }
    }

    // misk compiles against JDK 17, so the JDK 21 APIs below are reached by reflection.

    private fun newVirtualThreadFactory(namePrefix: String): ThreadFactory =
      invokeJdk21Api("Virtual threads") {
        // JDK 21+: Thread.ofVirtual().name(namePrefix, 0).factory()
        val builder = Thread::class.java.getMethod("ofVirtual").invoke(null)
        val builderClass = Class.forName("java.lang.Thread\$Builder")
        val namedBuilder =
          builderClass
            .getMethod("name", String::class.java, Long::class.javaPrimitiveType)
            .invoke(builder, namePrefix, 0L)
        builderClass.getMethod("factory").invoke(namedBuilder) as ThreadFactory
      }

    private fun newThreadPerTaskExecutor(threadFactory: ThreadFactory): ExecutorService =
      invokeJdk21Api("Thread-per-task executors") {
        // JDK 21+: Executors.newThreadPerTaskExecutor(threadFactory)
        Executors::class
          .java
          .getMethod("newThreadPerTaskExecutor", ThreadFactory::class.java)
          .invoke(null, threadFactory) as ExecutorService
      }

    private fun <T> invokeJdk21Api(feature: String, block: () -> T): T =
      try {
        block()
      } catch (e: InvocationTargetException) {
        throw e.cause ?: e
      } catch (e: ReflectiveOperationException) {
        throw IllegalStateException("$feature need JDK 21+; this runtime is ${Runtime.version()}", e)
      }
  }
}
