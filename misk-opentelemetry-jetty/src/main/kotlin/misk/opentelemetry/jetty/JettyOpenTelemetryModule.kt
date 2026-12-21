package misk.opentelemetry.jetty

import misk.inject.KAbstractModule
import misk.opentelemetry.openTelemetryMetricsExporting

/**
 * Installs the Jetty-only OpenTelemetry observers ([OpenTelemetryJettyMetricsModule] and
 * [OpenTelemetryConnectionMetricsModule]) when Jetty is enabled and the process-wide SDK exports metrics (see
 * [openTelemetryMetricsExporting]). Otherwise the observers would poll active connections every 500ms just to record
 * into no-op meters. Legacy Prometheus Jetty collectors are unaffected.
 *
 * @param observedUnixDomainSockets limits which Unix domain sockets get connection metrics, by path; `null` observes
 *   every socket Misk listens on
 * @param metricsExporting whether to install the observers when Jetty is enabled. The default is evaluated when the
 *   module is constructed, so call [misk.opentelemetry.initializeOpenTelemetrySdk] first: before the SDK is built,
 *   [openTelemetryMetricsExporting] sees only environment variables and system properties, not `customize` defaults.
 */
class JettyOpenTelemetryModule
@JvmOverloads
constructor(
  private val jettyEnabled: Boolean,
  private val observedUnixDomainSockets: Set<String>? = null,
  private val metricsExporting: Boolean = openTelemetryMetricsExporting(),
) : KAbstractModule() {
  override fun configure() {
    if (!jettyEnabled || !metricsExporting) return
    install(OpenTelemetryJettyMetricsModule())
    install(OpenTelemetryConnectionMetricsModule(observedUnixDomainSockets))
  }
}
