# misk-opentelemetry-jdbc

OpenTelemetry connection-pool metrics for the HikariCP pools Misk's `JdbcModule` builds, using the
upstream [`opentelemetry-hikaricp-3.0`](https://github.com/open-telemetry/opentelemetry-java-instrumentation/tree/main/instrumentation/hikaricp-3.0/library)
library. Bind the SDK with [`misk-opentelemetry`](../misk-opentelemetry/README.md) first, then install:

```kotlin
val openTelemetry = initializeOpenTelemetrySdk(serviceName = appName)
MiskApplication(
  // ...
  OpenTelemetryModule(openTelemetry),
  OpenTelemetryJdbcModule(),
).run(args)
```

Every data source, writers and readers alike, then records `db.client.connection.*` metrics,
such as `count` (by `db.client.connection.state`), `limit`, `idle.min`, `pending_requests`,
`create_time`, `wait_time` and `use_time`, labeled with the pool name
(`db.client.connection.pool.name`, the data source qualifier's simple name).

The pool's existing metrics tracker keeps recording underneath: the factory passed to `JdbcModule`,
or Misk's Prometheus `hikaricp_*` tracker. OpenTelemetry wraps it, so services can move dashboards
and alerts before the legacy metrics are removed. The wrapping goes through `misk-jdbc`'s
`MetricsTrackerFactoryDecorator` multibinding, which other modules can use too.

`OpenTelemetryJdbcModule` records only when the process-wide SDK exports metrics
(`openTelemetryMetricsExporting()`). That default is evaluated when the module is constructed, so
initialize the SDK first, as above; pass `metricsExporting` to apply a different rule.

The metric names follow the database semantic conventions selected when the first pool starts.
`initializeOpenTelemetrySdk` selects the stable `db.client.connection.*` names unless an explicit
database mode such as `database/dup` is configured.

The upstream library is an `-alpha` release; keep it on the same OpenTelemetry instrumentation
version as the rest of Misk.
