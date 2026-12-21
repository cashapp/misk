package misk.jdbc

import com.zaxxer.hikari.metrics.MetricsTrackerFactory

/**
 * Wraps the HikariCP [MetricsTrackerFactory] of every data source a [JdbcModule] binds, writers and readers alike.
 *
 * Bind implementations into the unqualified multibinder, for example `multibind<MetricsTrackerFactoryDecorator>()`.
 * Each decorator receives the factory resolved so far: the one passed to [JdbcModule], else a Prometheus factory for
 * the injector's [io.prometheus.client.CollectorRegistry]. It is `null` only when no registry can be injected, for
 * example with explicit bindings required. Decorators apply in binding order, and the last result is the pool's
 * factory.
 */
interface MetricsTrackerFactoryDecorator {
  fun decorate(factory: MetricsTrackerFactory?): MetricsTrackerFactory?
}
