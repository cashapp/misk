package misk.opentelemetry

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.common.export.MemoryMode
import io.opentelemetry.sdk.metrics.Aggregation
import io.opentelemetry.sdk.metrics.InstrumentType
import io.opentelemetry.sdk.metrics.data.AggregationTemporality
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.metrics.export.MetricExporter

/**
 * Counts metric exports that have started and not yet completed. `PeriodicMetricReader` stops waiting for an export
 * after its exporter timeout, and `OpenTelemetrySdk.close` cancels whatever is still in flight, so an export that is
 * retrying through a brief collector outage loses its data at shutdown unless shutdown waits for it here first.
 */
internal class InFlightMetricExports {
  private val lock = Object()
  private var inFlight = 0

  /** Wraps [exporter] so this tracker counts its exports. */
  fun track(exporter: MetricExporter): MetricExporter = TrackingMetricExporter(exporter)

  /** Waits until no export is in flight, or [deadlineNanos] (a [System.nanoTime] value) passes. */
  fun awaitCompleted(deadlineNanos: Long): Boolean {
    synchronized(lock) {
      while (inFlight > 0) {
        val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000
        if (remainingMs <= 0) return false
        lock.wait(remainingMs)
      }
    }
    return true
  }

  private fun started() = synchronized(lock) { inFlight++ }

  private fun completed() =
    synchronized(lock) {
      inFlight--
      lock.notifyAll()
    }

  /** Forwards every call to [delegate], including the memory mode and aggregation selectors the SDK reads. */
  private inner class TrackingMetricExporter(private val delegate: MetricExporter) : MetricExporter {
    override fun export(metrics: Collection<MetricData>): CompletableResultCode {
      started()
      val result =
        try {
          delegate.export(metrics)
        } catch (e: Throwable) {
          completed()
          throw e
        }
      return result.whenComplete(::completed)
    }

    override fun flush(): CompletableResultCode = delegate.flush()

    override fun shutdown(): CompletableResultCode = delegate.shutdown()

    override fun getAggregationTemporality(instrumentType: InstrumentType): AggregationTemporality =
      delegate.getAggregationTemporality(instrumentType)

    override fun getDefaultAggregation(instrumentType: InstrumentType): Aggregation =
      delegate.getDefaultAggregation(instrumentType)

    override fun getMemoryMode(): MemoryMode = delegate.getMemoryMode()

    override fun toString(): String = delegate.toString()
  }
}
