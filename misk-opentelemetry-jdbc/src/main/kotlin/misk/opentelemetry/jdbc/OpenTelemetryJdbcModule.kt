package misk.opentelemetry.jdbc

import com.google.inject.multibindings.OptionalBinder
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.hikaricp.v3_0.HikariTelemetry
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.util.Optional
import misk.inject.KAbstractModule
import misk.jdbc.MetricsTrackerFactoryDecorator
import misk.opentelemetry.openTelemetryMetricsExporting

/**
 * Records OpenTelemetry `db.client.connection.*` metrics for every HikariCP pool a [misk.jdbc.JdbcModule] binds,
 * writers and readers alike, when the process-wide SDK exports metrics (see [openTelemetryMetricsExporting]). The
 * pool's existing metrics tracker, Misk's Prometheus tracker by default, keeps recording underneath, so services can
 * move dashboards and alerts to the OpenTelemetry metrics before the legacy ones are removed.
 *
 * The metrics follow whichever database semantic conventions are selected when the first pool starts.
 * [misk.opentelemetry.initializeOpenTelemetrySdk] selects the stable `db.client.connection.*` names unless an explicit
 * database mode is configured.
 *
 * @param metricsExporting whether to record the OpenTelemetry metrics. The default is evaluated when the module is
 *   constructed, so call [misk.opentelemetry.initializeOpenTelemetrySdk] first: before the SDK is built,
 *   [openTelemetryMetricsExporting] sees only environment variables and system properties, not `customize` defaults.
 */
class OpenTelemetryJdbcModule
@JvmOverloads
constructor(private val metricsExporting: Boolean = openTelemetryMetricsExporting()) : KAbstractModule() {
  override fun configure() {
    if (!metricsExporting) return
    OptionalBinder.newOptionalBinder(binder(), OpenTelemetry::class.java)
    multibind<MetricsTrackerFactoryDecorator>().to(OpenTelemetryMetricsTrackerFactoryDecorator::class.java)
  }

  override fun equals(other: Any?): Boolean =
    other is OpenTelemetryJdbcModule && other.metricsExporting == metricsExporting

  override fun hashCode(): Int = javaClass.hashCode() * 31 + metricsExporting.hashCode()
}

/** Without an [OpenTelemetry] binding, pools keep their factory unchanged. */
@Singleton
internal class OpenTelemetryMetricsTrackerFactoryDecorator @Inject constructor(openTelemetry: Optional<OpenTelemetry>) :
  MetricsTrackerFactoryDecorator {
  private val hikariTelemetry = openTelemetry.map(HikariTelemetry::create).orElse(null)

  override fun decorate(factory: MetricsTrackerFactory?): MetricsTrackerFactory? =
    hikariTelemetry?.createMetricsTrackerFactory(factory) ?: factory
}
