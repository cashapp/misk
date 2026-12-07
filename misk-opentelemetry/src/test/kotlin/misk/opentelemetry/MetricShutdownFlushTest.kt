package misk.opentelemetry

import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.common.export.MemoryMode
import io.opentelemetry.sdk.metrics.Aggregation
import io.opentelemetry.sdk.metrics.InstrumentType
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.AggregationTemporality
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.metrics.data.MetricDataType
import io.opentelemetry.sdk.metrics.export.MetricExporter
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

internal class MetricShutdownFlushTest {
  private val scheduler = Executors.newSingleThreadScheduledExecutor()

  @AfterEach
  fun stopScheduler() {
    scheduler.shutdownNow()
  }

  @Test
  fun `closing waits for exports the reader stopped waiting for`() {
    // The reader gives up on an export after 50ms; this one takes 500ms, like one retrying through a brief collector
    // outage. Closing the SDK directly would cancel it.
    val exporter = SlowExporter(exportDuration = Duration.ofMillis(500))
    val exports = InFlightMetricExports()
    val sdk = sdk(exports.track(exporter))
    sdk.getMeter("test").counterBuilder("requests").build().add(1)

    closeAfterMetricExports(sdk, exports, Duration.ofSeconds(10))

    assertThat(exporter.deliveredRequests).isEqualTo(1)
  }

  @Test
  fun `closing stops at the timeout even when the collector never answers`() {
    val exporter = SlowExporter(exportDuration = null)
    val exports = InFlightMetricExports()
    val sdk = sdk(exports.track(exporter))
    sdk.getMeter("test").counterBuilder("requests").build().add(1)

    val startNanos = System.nanoTime()
    closeAfterMetricExports(sdk, exports, Duration.ofMillis(300))

    // The SDK's own shutdown waits up to 5 seconds for its final flush; the timeout covers that too.
    assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofSeconds(2))
    assertThat(exporter.deliveredRequests).isZero()
  }

  @Test
  fun `tracked exporter keeps the selectors the SDK reads`() {
    val tracked = InFlightMetricExports().track(SlowExporter(exportDuration = null))

    assertThat(tracked.memoryMode).isEqualTo(MemoryMode.REUSABLE_DATA)
    assertThat(tracked.getAggregationTemporality(InstrumentType.COUNTER)).isEqualTo(AggregationTemporality.DELTA)
    assertThat(tracked.getDefaultAggregation(InstrumentType.HISTOGRAM)).isSameAs(EXPONENTIAL_HISTOGRAM)
  }

  /** Exports only when flushed, and stops waiting for an export after 50ms. */
  private fun sdk(exporter: MetricExporter): OpenTelemetrySdk =
    OpenTelemetrySdk.builder()
      .setMeterProvider(
        SdkMeterProvider.builder()
          .registerMetricReader(
            PeriodicMetricReader.builder(exporter)
              .setInterval(Duration.ofHours(1))
              .setExporterTimeout(Duration.ofMillis(50))
              .build()
          )
          .build()
      )
      .build()

  /**
   * Completes each export [exportDuration] after it starts, or never when `null`. Like the OTLP exporters, [shutdown]
   * fails exports still in flight. [deliveredRequests] sums the counter values of exports that completed.
   */
  private inner class SlowExporter(private val exportDuration: Duration?) : MetricExporter {
    private val pending = mutableMapOf<CompletableResultCode, Long>()
    @Volatile var deliveredRequests = 0L

    override fun export(metrics: Collection<MetricData>): CompletableResultCode {
      val result = CompletableResultCode()
      // Read the values now: with reusable data, the SDK reuses these objects once the reader stops waiting.
      val requests =
        metrics
          .filter { it.type == MetricDataType.LONG_SUM }
          .sumOf { metric -> metric.longSumData.points.sumOf { it.value } }
      synchronized(pending) { pending[result] = requests }
      exportDuration?.let { duration ->
        scheduler.schedule({ complete(result) }, duration.toMillis(), TimeUnit.MILLISECONDS)
      }
      return result
    }

    private fun complete(result: CompletableResultCode) {
      val requests = synchronized(pending) { pending.remove(result) } ?: return
      deliveredRequests += requests
      result.succeed()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

    override fun shutdown(): CompletableResultCode {
      val cancelled = synchronized(pending) { pending.keys.toList().also { pending.clear() } }
      cancelled.forEach { it.fail() }
      return CompletableResultCode.ofSuccess()
    }

    override fun getAggregationTemporality(instrumentType: InstrumentType) = AggregationTemporality.DELTA

    override fun getDefaultAggregation(instrumentType: InstrumentType): Aggregation =
      if (instrumentType == InstrumentType.HISTOGRAM) EXPONENTIAL_HISTOGRAM else Aggregation.defaultAggregation()

    override fun getMemoryMode() = MemoryMode.REUSABLE_DATA
  }

  private companion object {
    val EXPONENTIAL_HISTOGRAM: Aggregation = Aggregation.base2ExponentialBucketHistogram()
  }
}
