package misk.jdbc

import com.google.inject.Guice
import com.google.inject.Injector
import com.google.inject.Module
import com.zaxxer.hikari.metrics.IMetricsTracker
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import com.zaxxer.hikari.metrics.prometheus.PrometheusMetricsTrackerFactory
import io.prometheus.client.CollectorRegistry
import jakarta.inject.Qualifier
import misk.environment.DeploymentModule
import misk.inject.KAbstractModule
import misk.inject.keyOf
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import wisp.deployment.TESTING

internal class MetricsTrackerFactoryDecoratorTest {
  @Test
  fun `decorators wrap the Prometheus factory of writer and reader pools`() {
    val decorator = RecordingDecorator()
    val injector = injector(decorator)

    withRunningPools(injector) {
      assertThat(decorator.received).hasSize(2).allMatch { it is PrometheusMetricsTrackerFactory }
      assertThat(decorator.trackedPools).containsExactlyInAnyOrder("DecoratedWriter", "DecoratedReader")
    }
  }

  @Test
  fun `decorators apply in binding order`() {
    val first = RecordingDecorator()
    val second = RecordingDecorator()
    val injector = injector(first, second)

    withRunningPools(injector) {
      assertThat(first.received).allMatch { it is PrometheusMetricsTrackerFactory }
      assertThat(second.received).isEqualTo(first.returned)
    }
  }

  private fun injector(vararg decorators: MetricsTrackerFactoryDecorator): Injector {
    val config = DataSourceConfig(type = DataSourceType.HSQLDB, database = "metrics_tracker_decorator")
    val decoratorModule =
      object : KAbstractModule() {
        override fun configure() {
          decorators.forEach { multibind<MetricsTrackerFactoryDecorator>().toInstance(it) }
          bind<CollectorRegistry>().toInstance(CollectorRegistry())
        }
      }
    val modules: List<Module> =
      listOf(
        DeploymentModule(TESTING),
        JdbcModule(
          qualifier = DecoratedWriter::class,
          config = config,
          readerQualifier = DecoratedReader::class,
          readerConfig = config,
          databasePool = RealDatabasePool,
          installHealthCheck = false,
          installSchemaMigrator = false,
        ),
        decoratorModule,
      )
    return Guice.createInjector(modules)
  }

  private fun withRunningPools(injector: Injector, block: () -> Unit) {
    val services =
      listOf(
        injector.getInstance(keyOf<DataSourceService>(DecoratedWriter::class)),
        injector.getInstance(keyOf<DataSourceService>(DecoratedReader::class)),
      )
    services.forEach { it.startAsync().awaitRunning() }
    try {
      block()
    } finally {
      services.forEach { it.stopAsync().awaitTerminated() }
    }
  }

  /** Records the factories it receives and returns, and the pools Hikari asks its factories to track. */
  private class RecordingDecorator : MetricsTrackerFactoryDecorator {
    val received = mutableListOf<MetricsTrackerFactory?>()
    val returned = mutableListOf<MetricsTrackerFactory>()
    val trackedPools = mutableListOf<String>()

    override fun decorate(factory: MetricsTrackerFactory?): MetricsTrackerFactory {
      received += factory
      val tracking = MetricsTrackerFactory { poolName, poolStats ->
        trackedPools += poolName
        factory?.create(poolName, poolStats) ?: object : IMetricsTracker {}
      }
      returned += tracking
      return tracking
    }
  }
}

@Qualifier @Target(AnnotationTarget.FIELD, AnnotationTarget.FUNCTION) internal annotation class DecoratedWriter

@Qualifier @Target(AnnotationTarget.FIELD, AnnotationTarget.FUNCTION) internal annotation class DecoratedReader
