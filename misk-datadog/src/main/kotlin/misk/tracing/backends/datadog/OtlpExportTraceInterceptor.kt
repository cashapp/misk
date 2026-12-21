@file:JvmName("OtlpExportTraceInterceptors")

package misk.tracing.backends.datadog

import datadog.trace.api.GlobalTracer
import datadog.trace.api.interceptor.MutableSpan
import datadog.trace.api.interceptor.TraceInterceptor
import java.net.URI
import java.net.URISyntaxException
import misk.logging.getLogger

private val logger = getLogger<OtlpExportTraceInterceptor>()

// Every OTLP/gRPC service (metrics, traces, logs) lives under this package, so the request path of an export call
// starts with it, e.g. /opentelemetry.proto.collector.metrics.v1.MetricsService/Export.
private const val OTLP_GRPC_COLLECTOR_PATH_PREFIX = "/opentelemetry.proto.collector."
private const val HTTP_URL_TAG = "http.url"
private const val SPAN_KIND_TAG = "span.kind"
private const val SPAN_KIND_CLIENT = "client"
private const val SCHEME_SEPARATOR = "://"
private const val OTLP_ENDPOINT_PROPERTY = "otel.exporter.otlp.endpoint"
private const val OTLP_PROTOCOL_PROPERTY = "otel.exporter.otlp.protocol"
private val OTLP_SIGNALS = listOf("metrics", "traces", "logs")
// The SDK's default OTLP protocol and the http/protobuf exporters' base endpoint when none is configured.
private const val DEFAULT_OTLP_PROTOCOL = "grpc"
private val OTLP_HTTP_PROTOCOLS = setOf("http/protobuf", "http/json")
private const val DEFAULT_OTLP_HTTP_ENDPOINT = "http://localhost:4318"

/**
 * Drops Datadog traces rooted at an OTLP export call.
 *
 * dd-java-agent instruments the OkHttp client the OTLP exporters use, so every periodic metric export (every 10s per
 * process) becomes a single-span `okhttp.request` root trace to the collector. Those traces describe the telemetry
 * pipeline rather than the service, so they only add APM noise and ingestion cost. Dropping the trace in the tracer
 * also keeps it out of APM trace metrics, which sampling rules would not.
 *
 * A root span is an export when it is an HTTP client span (the exporter's outgoing call) and its `http.url` either has
 * the OTLP/gRPC service path, or is exactly one of [otlpHttpExportUrls]. Requiring a client span keeps incoming
 * requests whose path happens to match, e.g. a probe to `/opentelemetry.proto.collector.*` hitting a catch-all route,
 * visible. OTLP/HTTP paths (`/v1/metrics`) are too common to match on their own, and the collector host may also serve
 * other APIs, so only the exact export URLs the configured endpoints resolve to are dropped. Only traces whose local
 * root span is the export call are dropped; an export made inside a service trace is kept.
 *
 * @param otlpHttpExportUrls export URLs as OkHttp renders them, see [otlpHttpExportUrls].
 */
internal class OtlpExportTraceInterceptor(private val otlpHttpExportUrls: Set<String>) : TraceInterceptor {
  override fun onTraceComplete(trace: Collection<MutableSpan>): Collection<MutableSpan> {
    val root = trace.firstOrNull()?.localRootSpan ?: return trace
    if (root.getTag(SPAN_KIND_TAG)?.toString() != SPAN_KIND_CLIENT) return trace
    val url = root.getTag(HTTP_URL_TAG)?.toString() ?: return trace
    return if (isOtlpGrpcExportUrl(url) || url in otlpHttpExportUrls) emptyList() else trace
  }

  // Unique among registered interceptors (dd-trace-java silently ignores duplicates); distinct from the priorities
  // commonly used by application trace interceptors.
  override fun priority(): Int = -1_000
}

internal fun isOtlpGrpcExportUrl(url: String?): Boolean {
  if (url == null) return false
  val authorityStart = url.indexOf(SCHEME_SEPARATOR)
  if (authorityStart < 0) return false
  val pathStart = url.indexOf('/', authorityStart + SCHEME_SEPARATOR.length)
  return pathStart >= 0 && url.startsWith(OTLP_GRPC_COLLECTOR_PATH_PREFIX, pathStart)
}

/**
 * The URLs the OTLP/HTTP exporters POST to, resolved the way the OpenTelemetry SDK resolves them: a per-signal endpoint
 * is used as-is, while the generic endpoint (or the default `http://localhost:4318`) gets `/v1/<signal>` appended. Only
 * signals exported with OTLP over HTTP are included; gRPC exports don't need this, their path identifies them. Each URL
 * is rendered as OkHttp renders a request URL, which is what dd-java-agent records as `http.url` (see [okHttpUrl]).
 *
 * @param configProperty looks up an OpenTelemetry SDK configuration property by its `otel.*` name.
 */
internal fun otlpHttpExportUrls(configProperty: (String) -> String?): Set<String> {
  fun property(name: String) = configProperty(name)?.takeIf { it.isNotBlank() }
  val base = (property(OTLP_ENDPOINT_PROPERTY) ?: DEFAULT_OTLP_HTTP_ENDPOINT).removeSuffix("/")
  val genericProtocol = property(OTLP_PROTOCOL_PROPERTY) ?: DEFAULT_OTLP_PROTOCOL
  return OTLP_SIGNALS.filter { signal ->
      val exporters = property("otel.$signal.exporter")?.split(',')?.map(String::trim) ?: listOf("otlp")
      "otlp" in exporters && (property("otel.exporter.otlp.$signal.protocol") ?: genericProtocol) in OTLP_HTTP_PROTOCOLS
    }
    .mapNotNullTo(mutableSetOf()) { signal ->
      okHttpUrl(property("otel.exporter.otlp.$signal.endpoint") ?: "$base/v1/$signal")
    }
}

/**
 * Renders [url] without its query and fragment as OkHttp renders a request URL: scheme and host lowercased, IPv6 hosts
 * bracketed, default ports omitted, and an empty path as `/`. Returns null for URLs OkHttp would reject.
 */
internal fun okHttpUrl(url: String): String? {
  val uri =
    try {
      URI(url.trim())
    } catch (_: URISyntaxException) {
      return null
    }
  val scheme = uri.scheme?.lowercase()
  val defaultPort =
    when (scheme) {
      "http" -> 80
      "https" -> 443
      else -> return null
    }
  // URI.host keeps the brackets of an IPv6 literal.
  val host = uri.host?.lowercase() ?: return null
  val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
  return "$scheme://$host$port${uri.rawPath.orEmpty().ifEmpty { "/" }}"
}

/**
 * Registers an [OtlpExportTraceInterceptor] with the Datadog tracer installed by dd-java-agent, so traces rooted at an
 * OpenTelemetry OTLP export call are dropped. Without a Datadog tracer this logs and does nothing.
 *
 * @param configProperty looks up a property of the resolved OpenTelemetry SDK configuration by its `otel.*` name; it
 *   determines the OTLP/HTTP export URLs. For example, pass `config::getString` for the configuration
 *   `misk.opentelemetry.initializeOpenTelemetrySdk` passes to `onInitialized`.
 */
fun registerOtlpExportTraceInterceptor(configProperty: (String) -> String?) {
  if (!GlobalTracer.get().addTraceInterceptor(OtlpExportTraceInterceptor(otlpHttpExportUrls(configProperty)))) {
    // Usually there is no dd-java-agent tracer (agent not attached, or DD_TRACE_ENABLED=false), so nothing is traced
    // and there are no export traces to drop. A real tracer only rejects an interceptor whose priority is taken.
    logger.info {
      "Datadog tracer did not accept the OTLP export trace interceptor " +
        "(no dd-java-agent tracer installed, or its priority is already taken)"
    }
  }
}
