@file:JvmName("OpenTelemetryInitialization")

package misk.opentelemetry

import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.runtimetelemetry.RuntimeTelemetry
import io.opentelemetry.instrumentation.runtimetelemetry.internal.Experimental
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdkBuilder
import io.opentelemetry.sdk.autoconfigure.internal.AutoConfigureUtil
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties
import io.opentelemetry.sdk.common.CompletableResultCode
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import misk.logging.getLogger

private val logger = getLogger<OpenTelemetryModule>()
private const val METRICS_EXPORTER_PROPERTY = "otel.metrics.exporter"
private const val SEMCONV_STABILITY_OPT_IN_PROPERTY = "otel.semconv-stability.opt-in"
private const val SEMCONV_STABILITY_OPT_IN_ENV = "OTEL_SEMCONV_STABILITY_OPT_IN"
private const val STABLE_DATABASE_SEMCONV = "database"

/**
 * How long the SDK shutdown hook waits for running Misk applications to stop before closing the SDK anyway. It is long
 * enough for an application to sleep through its web server's drain, which can exceed a platform's termination grace
 * period; an application that stalls past that grace period is killed before the SDK's final flush.
 */
private val APPLICATION_STOP_TIMEOUT = Duration.ofSeconds(60)

/**
 * The default for how long the SDK shutdown hook spends flushing metrics, waiting for in-flight exports and shutting
 * the SDK down, after applications have stopped. Kubernetes kills the process once its termination grace period ends
 * (30 seconds by default, less any preStop delay), so this leaves room for the application's own shutdown.
 */
private val DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(10)

/** The SDK initialized by this process's first [initializeOpenTelemetrySdk] call; later calls are no-ops. */
private val initializedSdk = AtomicReference<OpenTelemetry>()
private val initializationLock = Any()

/**
 * Whether the SDK built by [initializeOpenTelemetrySdk] exports metrics, from its resolved configuration; `null` before
 * it is built, or when another component published the global instance.
 */
@Volatile internal var initializedMetricsExporting: Boolean? = null

private data class OpenTelemetryOptions(
  /** The SDK is enabled and exports metrics; otherwise every meter is a no-op. */
  val metricsExporting: Boolean = false,
  val emitExperimentalJfrMetrics: Boolean = false,
  val config: ConfigProperties? = null,
)

/**
 * Adds stable database semantic conventions to the configured opt-ins unless they already select a database mode, such
 * as `database/dup` while dashboards migrate from the old conventions.
 */
internal fun stableDatabaseSemconvOptIns(configuredValue: String?): String {
  val optIns = configuredValue.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).distinct()
  val selectsDatabase = optIns.any { it == STABLE_DATABASE_SEMCONV || it.startsWith("$STABLE_DATABASE_SEMCONV/") }
  return (if (selectsDatabase) optIns else optIns + STABLE_DATABASE_SEMCONV).joinToString(",")
}

private fun configureStableDatabaseSemconv() {
  val configuredValue =
    System.getProperty(SEMCONV_STABILITY_OPT_IN_PROPERTY) ?: System.getenv(SEMCONV_STABILITY_OPT_IN_ENV)
  System.setProperty(SEMCONV_STABILITY_OPT_IN_PROPERTY, stableDatabaseSemconvOptIns(configuredValue))
}

/**
 * An autoconfigure builder with Misk's base configuration: [serviceName] as the default `otel.service.name`.
 * [initializeOpenTelemetrySdk] builds the process SDK from it; use it directly for an additional, non-global SDK that
 * should be configured the same way.
 *
 * @param serviceName used as the default OTel service name; OTEL_SERVICE_NAME overrides it.
 */
@JvmOverloads
fun openTelemetrySdkBuilder(serviceName: String? = null): AutoConfiguredOpenTelemetrySdkBuilder {
  val builder = AutoConfiguredOpenTelemetrySdk.builder()
  serviceName?.let { name -> builder.addPropertiesSupplier { mapOf("otel.service.name" to name) } }
  return builder
}

/**
 * Initializes the OpenTelemetry SDK with OpenTelemetry autoconfigure, so the standard `OTEL_*` environment variables
 * and `otel.*` system properties apply with autoconfigure's defaults
 * (https://opentelemetry.io/docs/specs/otel/configuration/sdk-environment-variables/).
 *
 * This function should be called early in the application lifecycle, before Guice binding, to ensure the SDK is
 * available globally from the start. Pass the result to [OpenTelemetryModule] to bind it for injection. Only the first
 * call in a process initializes the SDK; later calls return it and ignore their arguments.
 *
 * In addition to autoconfigure, the SDK starts from [openTelemetrySdkBuilder], and:
 * - Database instrumentation uses stable `db.client.connection.*` semantic conventions unless
 *   `OTEL_SEMCONV_STABILITY_OPT_IN` already selects a database mode (for example `database/dup`). Other selections are
 *   preserved.
 * - JVM runtime metrics are registered on the SDK. Set
 *   `OTEL_INSTRUMENTATION_RUNTIME_TELEMETRY_EMIT_EXPERIMENTAL_JFR_METRICS=true` to add JFR-based metrics; they increase
 *   memory usage and only start when metrics export.
 * - The SDK is closed by a shutdown hook that first waits (up to 60 seconds) for Misk applications binding
 *   [OpenTelemetryModule] to stop, so metrics recorded while they drain are still exported. The hook then flushes
 *   metrics, spans and logs together, waits for in-flight metric exports, such as one retrying through a brief
 *   collector outage, because closing the SDK cancels them, and shuts the SDK down, all within [shutdownTimeout]. It
 *   waits only for the exports of autoconfigured metric exporters: a metric reader that `customize` registers itself is
 *   flushed, but its in-flight exports are not waited for. An application still stopping when the platform kills the
 *   process, such as at the end of a Kubernetes termination grace period, loses its final export interval.
 *   Autoconfigure's own shutdown hook is disabled, since it could close the SDK while services are still stopping.
 *
 * @param serviceName used as the default OTel service name; OTEL_SERVICE_NAME overrides it. Note that this default
 *   (like any `otel.service.name` value) takes precedence over a `service.name` entry in OTEL_RESOURCE_ATTRIBUTES.
 * @param customize applies application defaults and customizers to the autoconfigure builder before the SDK is built.
 *   Properties it supplies are defaults; environment variables and system properties take precedence over them.
 * @param onInitialized receives the resolved configuration once the SDK is built and published globally. It is not
 *   called when another component already published a global OpenTelemetry instance, or when declarative configuration
 *   (`otel.config.file`) leaves no resolved properties.
 * @param shutdownTimeout bounds the shutdown hook's flush, in-flight exports and SDK shutdown together, once
 *   applications have stopped. Keep it, plus the application's own shutdown, within the time the platform allows the
 *   process to stop, such as a Kubernetes termination grace period less any preStop delay.
 */
@JvmOverloads
fun initializeOpenTelemetrySdk(
  serviceName: String? = null,
  customize: (AutoConfiguredOpenTelemetrySdkBuilder) -> Unit = {},
  onInitialized: (ConfigProperties) -> Unit = {},
  shutdownTimeout: Duration = DEFAULT_SHUTDOWN_TIMEOUT,
): OpenTelemetry {
  // Fast path after the fully initialized SDK has been safely published.
  initializedSdk.get()?.let {
    return it
  }

  return synchronized(initializationLock) {
    // The SDK can only be registered as the global instance once per process. Recheck after
    // acquiring the lock so concurrent callers return the first fully initialized result.
    initializedSdk.get()?.let {
      return@synchronized it
    }

    // Database semantic-convention selection is cached when OTel Java instrumentation first loads.
    // Configure it before building and globally publishing the SDK.
    configureStableDatabaseSemconv()

    val inFlightExports = InFlightMetricExports()
    val configuredSdk = processSdkBuilder(serviceName, customize, inFlightExports).build()
    val sdk = configuredSdk.openTelemetrySdk

    // Publish separately from building so that only a conflicting global, not a failure in `customize` or while
    // building, falls back to the existing instance.
    val (otel, options) =
      try {
        GlobalOpenTelemetry.set(sdk)
        val config = AutoConfigureUtil.getConfig(configuredSdk)
        sdk to
          OpenTelemetryOptions(
            metricsExporting =
              config?.getBoolean("otel.sdk.disabled", false) == false &&
                exportsMetrics(config.getString(METRICS_EXPORTER_PROPERTY)),
            emitExperimentalJfrMetrics =
              config?.getBoolean("otel.instrumentation.runtime-telemetry.emit-experimental-jfr-metrics", false) == true,
            config = config,
          )
      } catch (e: IllegalStateException) {
        // GlobalOpenTelemetry was already set by something OTHER than this function. That usually means something
        // called GlobalOpenTelemetry.get() before this ran, permanently latching the global instance to a no-op — in
        // which case no metrics will be exported. The exception's cause points at the call site that set it first.
        sdk.close()
        logger.warn(e) { "OpenTelemetry global instance already set; using it as-is" }
        GlobalOpenTelemetry.get() to null
      }

    options?.config?.let(onInitialized)
    initializedMetricsExporting = options?.metricsExporting

    val runtimeMetricsBuilder = RuntimeTelemetry.builder(otel)
    // JFR recording costs memory and CPU even with a no-op meter, so only start it when metrics export.
    if (options?.metricsExporting == true && options.emitExperimentalJfrMetrics) {
      // Add JFR-only metrics without replacing the stable MXBean-backed runtime metrics.
      Experimental.setEmitExperimentalJfrMetrics(runtimeMetricsBuilder, true)
    }
    val runtimeMetrics = runtimeMetricsBuilder.build()
    val ownsSdk = options != null
    Runtime.getRuntime()
      .addShutdownHook(
        Thread(
          {
            if (!RunningApplications.awaitStopped(APPLICATION_STOP_TIMEOUT)) {
              logger.warn {
                "Closing the OpenTelemetry SDK with a Misk application still running after $APPLICATION_STOP_TIMEOUT"
              }
            }
            runtimeMetrics.close()
            if (ownsSdk) closeAfterMetricExports(sdk, inFlightExports, shutdownTimeout)
          },
          "opentelemetry-sdk-shutdown",
        )
      )
    initializedSdk.set(otel)
    otel
  }
}

/**
 * The process SDK's builder: Misk's base configuration, then the application's [customize], then [inFlightExports]
 * tracking. Tracking is registered last, so the application's metric exporter customizers see the configured exporter
 * rather than the tracking wrapper, and the tracker counts the exporter they produce.
 */
internal fun processSdkBuilder(
  serviceName: String?,
  customize: (AutoConfiguredOpenTelemetrySdkBuilder) -> Unit,
  inFlightExports: InFlightMetricExports,
): AutoConfiguredOpenTelemetrySdkBuilder {
  val builder = openTelemetrySdkBuilder(serviceName).disableShutdownHook()
  customize(builder)
  builder.addMetricExporterCustomizer { exporter, _ -> inFlightExports.track(exporter) }
  return builder
}

/**
 * Flushes [sdk]'s metrics, spans and logs, waits for every in-flight metric export, then shuts [sdk] down, within
 * [timeout] altogether. Shutting down first would cancel exports still in flight and drop their data.
 */
internal fun closeAfterMetricExports(sdk: OpenTelemetrySdk, exports: InFlightMetricExports, timeout: Duration) {
  val deadlineNanos = System.nanoTime() + timeout.toNanos()
  // Flush every signal at once, so a slow metric export doesn't use up the time spans and logs need.
  CompletableResultCode.ofAll(
      listOf(sdk.sdkMeterProvider.forceFlush(), sdk.sdkTracerProvider.forceFlush(), sdk.sdkLoggerProvider.forceFlush())
    )
    // forceFlush only signals each reader's and processor's worker, so every wait comes out of the one deadline.
    .join(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS)
  if (!exports.awaitCompleted(deadlineNanos)) {
    logger.warn { "Shutting down the OpenTelemetry SDK with metric exports still in flight after $timeout" }
  }
  // Shutting down blocks on the readers' final flush, which an unreachable collector can hold for seconds, and finishes
  // span and log shutdown asynchronously on their workers. A daemon thread waits for both within the timeout, and the
  // exiting JVM abandons it.
  val shutdown =
    thread(name = "opentelemetry-sdk-close", isDaemon = true) {
      sdk.shutdown().join(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS)
    }
  shutdown.join(TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(1))
  if (shutdown.isAlive) {
    logger.warn { "The OpenTelemetry SDK was still shutting down after $timeout" }
  }
}
