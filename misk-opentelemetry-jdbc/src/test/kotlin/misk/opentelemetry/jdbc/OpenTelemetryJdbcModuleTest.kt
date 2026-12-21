package misk.opentelemetry.jdbc

import com.google.inject.Guice
import com.google.inject.Module
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import io.prometheus.client.CollectorRegistry
import jakarta.inject.Qualifier
import misk.environment.DeploymentModule
import misk.inject.KAbstractModule
import misk.inject.keyOf
import misk.jdbc.DataSourceConfig
import misk.jdbc.DataSourceService
import misk.jdbc.DataSourceType
import misk.jdbc.JdbcModule
import misk.jdbc.RealDatabasePool
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import wisp.deployment.TESTING

internal class OpenTelemetryJdbcModuleTest {
  private val reader = InMemoryMetricReader.create()
  private val meterProvider = SdkMeterProvider.builder().registerMetricReader(reader).build()
  private val openTelemetry = OpenTelemetrySdk.builder().setMeterProvider(meterProvider).build()
  private val collectorRegistry = CollectorRegistry()

  @AfterEach
  fun closeSdk() {
    meterProvider.close()
  }

  @Test
  fun `pools record OpenTelemetry connection metrics and keep their Prometheus metrics`() {
    val observed = observeRunningPool(OpenTelemetryJdbcModule(metricsExporting = true))

    assertThat(observed.openTelemetry.keys)
      .contains(
        "db.client.connection.count",
        "db.client.connection.limit",
        "db.client.connection.idle.min",
        "db.client.connection.pending_requests",
      )
    assertThat(
        observed.openTelemetry.getValue("db.client.connection.count").longSumData.points.map {
          it.attributes[POOL_NAME]
        }
      )
      .containsOnly("OtelPool")
    assertThat(observed.prometheusConnections).isNotNull()
  }

  @Test
  fun `nothing is recorded when metrics do not export`() {
    val observed = observeRunningPool(OpenTelemetryJdbcModule(metricsExporting = false))

    assertThat(observed.openTelemetry.keys).noneMatch { it.startsWith("db.client.connection") }
    assertThat(observed.prometheusConnections).isNotNull()
  }

  /** Hikari's Prometheus collector drops a pool's samples when it closes, so both are read while the pool runs. */
  private fun observeRunningPool(module: OpenTelemetryJdbcModule): ObservedMetrics {
    val bindings =
      object : KAbstractModule() {
        override fun configure() {
          bind<OpenTelemetry>().toInstance(openTelemetry)
          bind<CollectorRegistry>().toInstance(collectorRegistry)
        }
      }
    val modules: List<Module> =
      listOf(
        DeploymentModule(TESTING),
        JdbcModule(
          qualifier = OtelPool::class,
          config = DataSourceConfig(type = DataSourceType.HSQLDB, database = "otel_pool"),
          readerQualifier = null,
          readerConfig = null,
          databasePool = RealDatabasePool,
          installHealthCheck = false,
          installSchemaMigrator = false,
        ),
        module,
        bindings,
      )
    val service = Guice.createInjector(modules).getInstance(keyOf<DataSourceService>(OtelPool::class))
    service.startAsync().awaitRunning()
    try {
      service.dataSource.connection.use { it.createStatement().execute("VALUES 1") }
      return ObservedMetrics(
        openTelemetry = reader.collectAllMetrics().associateBy { it.name },
        prometheusConnections =
          collectorRegistry.getSampleValue("hikaricp_connections", arrayOf("pool"), arrayOf("OtelPool")),
      )
    } finally {
      service.stopAsync().awaitTerminated()
    }
  }

  private data class ObservedMetrics(val openTelemetry: Map<String, MetricData>, val prometheusConnections: Double?)

  private companion object {
    val POOL_NAME: AttributeKey<String> = AttributeKey.stringKey("db.client.connection.pool.name")

    init {
      // Select the stable names before any instrumentation class reads the setting, as initializeOpenTelemetrySdk does.
      System.setProperty("otel.semconv-stability.opt-in", "database")
    }
  }
}

@Qualifier @Target(AnnotationTarget.FIELD, AnnotationTarget.FUNCTION) internal annotation class OtelPool
