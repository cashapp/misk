package misk.opentelemetry.jetty

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.management.ObjectName
import misk.web.jetty.MeasuredQueuedThreadPool
import misk.web.jetty.MeasuredThreadPoolExecutor
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.jetty.ee9.servlet.ServletContextHandler
import org.eclipse.jetty.ee9.servlet.ServletHolder
import org.eclipse.jetty.jmx.MBeanContainer
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.server.handler.StatisticsHandler
import org.eclipse.jetty.unixdomain.server.UnixDomainServerConnector
import org.eclipse.jetty.util.thread.ExecutorThreadPool
import org.eclipse.jetty.util.thread.QueuedThreadPool
import org.junit.jupiter.api.Test

class OtelJettyMetricsServiceTest {
  @Test
  fun `selectors of a pre-started filesystem Unix socket connector are registered and removed`() {
    val provider = SdkMeterProvider.builder().registerMetricReader(InMemoryMetricReader.create()).build()
    val telemetry = OpenTelemetrySdk.builder().setMeterProvider(provider).build()
    val pool = QueuedThreadPool(20, 4)
    val server = Server(pool)
    server.addConnector(ServerConnector(server, 1, 1).apply { port = 0 })
    val socket = Files.createTempDirectory("uds").resolve("app.sock")
    // Misk starts filesystem Unix socket connectors before adding them, so Jetty treats them as unmanaged beans.
    val uds = UnixDomainServerConnector(server, 1, 1).apply { unixDomainPath = socket }
    server.handler = StatisticsHandler().apply { setHandler(ServletContextHandler()) }
    var observer: OtelJettyMetricsService? = null
    try {
      uds.start()
      server.addConnector(uds)
      server.start()
      assertThat(server.isUnmanaged(uds)).isTrue()
      val running =
        OtelJettyMetricsService(telemetry, server.handler as StatisticsHandler, MeasuredQueuedThreadPool(pool))
      observer = running
      running.startAsync().awaitRunning()
      val mbeans = server.getBean(MBeanContainer::class.java).mBeanServer
      val selectors = ObjectName("org.eclipse.jetty.io:context=*,type=managedselector,id=*")
      // One selector each for the TCP and the Unix socket connector.
      assertThat(mbeans.queryNames(selectors, null)).hasSize(2)

      running.stopAsync().awaitTerminated()
      assertThat(uds.getBeans(MBeanContainer::class.java)).isEmpty()
    } finally {
      observer?.takeIf { it.isRunning }?.stopAsync()?.awaitTerminated()
      server.stop()
      uds.stop()
      provider.close()
    }
  }

  @Test
  fun `running Jetty exports upstream JMX metrics and custom request metrics without duplicates`() {
    val reader = InMemoryMetricReader.create()
    val provider = SdkMeterProvider.builder().registerMetricReader(reader).build()
    val telemetry = OpenTelemetrySdk.builder().setMeterProvider(provider).build()
    val pool = QueuedThreadPool(20, 4)
    val server = Server(pool)
    val connector = ServerConnector(server, 1, 1).apply { port = 0 }
    server.addConnector(connector)
    val context =
      ServletContextHandler(ServletContextHandler.SESSIONS).apply {
        contextPath = "/orders"
        addServlet(
          ServletHolder(
            object : HttpServlet() {
              override fun doGet(request: HttpServletRequest, response: HttpServletResponse) {
                val session = request.getSession(true)
                if (request.requestURI.endsWith("/end")) session.invalidate()
                response.status = HttpServletResponse.SC_OK
              }
            }
          ),
          "/*",
        )
      }
    val statistics = StatisticsHandler().apply { setHandler(context) }
    server.handler = statistics
    var observer: OtelJettyMetricsService? = null
    try {
      // The service starts after JettyService: MBeanContainer must register already-running children.
      server.start()
      val running = OtelJettyMetricsService(telemetry, statistics, MeasuredQueuedThreadPool(pool))
      observer = running
      running.startAsync().awaitRunning()
      val container = server.getBean(MBeanContainer::class.java)
      assertThat(container).isNotNull
      val mbeans = container.mBeanServer
      val threadBean = mbeans.queryNames(QUEUED_THREAD_POOLS, null)
      val selectorBeans =
        mbeans.queryNames(ObjectName("org.eclipse.jetty.io:context=*,type=managedselector,id=*"), null)
      val sessionCacheBean =
        mbeans.queryNames(ObjectName("org.eclipse.jetty.session:context=*,type=defaultsessioncache,id=*"), null)
      assertThat(threadBean).hasSize(1)
      assertThat(selectorBeans).hasSize(1)
      assertThat(sessionCacheBean).hasSize(1)
      assertThat(mbeans.getAttribute(threadBean.single(), "maxThreads")).isEqualTo(20)
      assertThat(mbeans.getAttribute(sessionCacheBean.single(), "sessionsCurrent")).isEqualTo(0L)

      val nativeNames =
        setOf(
          "jetty.thread.count",
          "jetty.thread.limit",
          "jetty.thread.idle.count",
          "jetty.thread.busy.count",
          "jetty.thread.queue.size",
          "jetty.select.count",
          "jetty.session.count",
        )
      var jmx = awaitJmxMetrics(reader, nativeNames)
      assertThat(jmx.getValue("jetty.thread.limit").longSumData.points.single().value).isEqualTo(20)
      assertThat(jmx.getValue("jetty.session.count").longSumData.points.single().value).isZero()
      assertThat(
          jmx
            .getValue("jetty.session.count")
            .longSumData
            .points
            .single()
            .attributes
            .get(AttributeKey.stringKey("jetty.context"))
        )
        .isEqualTo(sessionCacheBean.single().getKeyProperty("context"))
      assertThat(jmx.getValue("jetty.select.count").longSumData.points.single().value).isGreaterThanOrEqualTo(0)

      val base = "http://localhost:${connector.localPort}/orders"
      val first = URL("$base/start").openConnection()
      first.getInputStream().use { it.read() }
      val cookie = first.getHeaderField("Set-Cookie").substringBefore(';')
      jmx = awaitJmxMetrics(reader, nativeNames)
      assertThat(jmx.getValue("jetty.session.count").longSumData.points.single().value).isEqualTo(1)
      val last = URL("$base/end").openConnection()
      last.setRequestProperty("Cookie", cookie)
      last.getInputStream().use { it.read() }
      awaitResponses2xx(statistics, 2)
      jmx = awaitJmxMetrics(reader, nativeNames)
      assertThat(jmx.getValue("jetty.session.count").longSumData.points.single().value).isZero()
      assertThat(jmx.getValue("jetty.select.count").longSumData.points.single().value).isGreaterThan(0)
      assertThat((mbeans.getAttribute(selectorBeans.single(), "selectCount") as Number).toLong()).isGreaterThan(0)
      val observedThreads = jmx.getValue("jetty.thread.count").longSumData.points.single().value
      val observedIdle = jmx.getValue("jetty.thread.idle.count").longSumData.points.single().value
      val observedBusy = jmx.getValue("jetty.thread.busy.count").longSumData.points.single().value
      assertThat(observedThreads).isPositive()
      assertThat(observedIdle).isBetween(0, observedThreads)
      assertThat(observedBusy).isBetween(0, observedThreads)
      assertThat(jmx.getValue("jetty.thread.queue.size").longSumData.points.single().value).isGreaterThanOrEqualTo(0)

      val collected = reader.collectAllMetrics()
      assertThat(collected.filter { it.name in nativeNames }).hasSize(nativeNames.size)
      assertThat(collected.filter { it.name in nativeNames }.map { it.instrumentationScopeInfo.name }.toSet())
        .containsExactly("io.opentelemetry.jmx")
      val custom = collected.associateBy { it.name }
      assertThat(custom.getValue("jetty.requests").instrumentationScopeInfo.name).isEqualTo("misk.jetty")
      assertThat(custom.getValue("jetty.requests").longSumData.points.single().value).isEqualTo(2)
      assertThat(custom.getValue("jetty.dispatches").longSumData.points.single().value).isEqualTo(2)
      assertThat(
          custom
            .getValue("jetty.responses")
            .longSumData
            .points
            .single { it.attributes.get(AttributeKey.stringKey("jetty.response.status_class")) == "2xx" }
            .value
        )
        .isEqualTo(2)
      // Jetty 12's core StatisticsHandler has no servlet async, error, or thrown-response counters.
      assertThat(custom.keys).doesNotContain("jetty.async.requests", "http.server.request.duration")

      running.stopAsync().awaitTerminated()
      assertThat(server.getBean(MBeanContainer::class.java)).isNull()
      assertThat(mbeans.queryNames(ObjectName("org.eclipse.jetty.*:*"), null)).isEmpty()
      // Servlet statistics stay registered with the SDK; JMX instruments close with the service.
      assertThat(reader.collectAllMetrics().map { it.name })
        .doesNotContainAnyElementsOf(nativeNames)
        .contains("jetty.requests")

      val restarted = OtelJettyMetricsService(telemetry, statistics, MeasuredQueuedThreadPool(pool))
      restarted.startAsync().awaitRunning()
      try {
        assertThat(server.getBean(MBeanContainer::class.java)).isNotSameAs(container)
        assertThat(
            awaitJmxMetrics(reader, nativeNames).getValue("jetty.thread.limit").longSumData.points.single().value
          )
          .isEqualTo(20)
        assertThat(reader.collectAllMetrics().single { it.name == "jetty.requests" }.longSumData.points.single().value)
          .isEqualTo(2)
      } finally {
        restarted.stopAsync().awaitTerminated()
      }
      assertThat(reader.collectAllMetrics().map { it.name })
        .doesNotContainAnyElementsOf(nativeNames)
        .contains("jetty.requests")
    } finally {
      observer?.takeIf { it.isRunning }?.stopAsync()?.awaitTerminated()
      server.stop()
      provider.close()
    }
  }

  @Test
  fun `a reloaded app's new Jetty server carries totals on the process SDK`() {
    // With delta temporality the SDK forgets an asynchronous counter that a collection does not observe.
    val reader = InMemoryMetricReader.createDelta()
    val provider = SdkMeterProvider.builder().registerMetricReader(reader).build()
    val telemetry = OpenTelemetrySdk.builder().setMeterProvider(provider).build()
    fun requestsDelta() =
      reader.collectAllMetrics().single { it.name == "jetty.requests" }.longSumData.points.single().value
    try {
      // Each hot reload builds a new server whose statistics start at zero. Each server handles one request
      // before a collection and one after it, and a collection also runs while no service is running.
      repeat(2) {
        val pool = QueuedThreadPool(8, 2)
        val server = Server(pool)
        val connector = ServerConnector(server, 1, 1).apply { port = 0 }
        server.addConnector(connector)
        val context =
          ServletContextHandler().apply {
            addServlet(
              ServletHolder(
                object : HttpServlet() {
                  override fun doGet(request: HttpServletRequest, response: HttpServletResponse) {
                    response.status = HttpServletResponse.SC_OK
                  }
                }
              ),
              "/*",
            )
          }
        val statistics = StatisticsHandler().apply { setHandler(context) }
        server.handler = statistics
        server.start()
        val service = OtelJettyMetricsService(telemetry, statistics, MeasuredQueuedThreadPool(pool))
        try {
          service.startAsync().awaitRunning()
          val url = URL("http://localhost:${connector.localPort}/")
          url.openConnection().getInputStream().use { it.read() }
          assertThat(requestsDelta()).isEqualTo(1)
          url.openConnection().getInputStream().use { it.read() }
        } finally {
          service.stopAsync().awaitTerminated()
          server.stop()
        }
        assertThat(requestsDelta()).isEqualTo(1)
      }
    } finally {
      provider.close()
    }
  }

  @Test
  fun `non queued Misk thread pool keeps only native thread observations`() {
    val reader = InMemoryMetricReader.create()
    val provider = SdkMeterProvider.builder().registerMetricReader(reader).build()
    val telemetry = OpenTelemetrySdk.builder().setMeterProvider(provider).build()
    val executor = ThreadPoolExecutor(4, 10, 60, TimeUnit.SECONDS, SynchronousQueue())
    val server = Server(ExecutorThreadPool(executor))
    val connector = ServerConnector(server, 1, 1).apply { port = 0 }
    server.addConnector(connector)
    val context =
      ServletContextHandler().apply {
        contextPath = "/orders"
        addServlet(
          ServletHolder(
            object : HttpServlet() {
              override fun doGet(request: HttpServletRequest, response: HttpServletResponse) {
                response.status = HttpServletResponse.SC_OK
              }
            }
          ),
          "/*",
        )
      }
    val statistics = StatisticsHandler().apply { setHandler(context) }
    server.handler = statistics
    var observer: OtelJettyMetricsService? = null
    try {
      server.start()
      val running = OtelJettyMetricsService(telemetry, statistics, MeasuredThreadPoolExecutor(executor))
      observer = running
      running.startAsync().awaitRunning()
      val mbeans = server.getBean(MBeanContainer::class.java).mBeanServer
      assertThat(mbeans.queryNames(QUEUED_THREAD_POOLS, null)).isEmpty()
      URL("http://localhost:${connector.localPort}/orders/ok").openStream().use { it.read() }
      val jmx = awaitJmxMetrics(reader, setOf("jetty.select.count"))
      assertThat(jmx.keys).doesNotContain("jetty.thread.count", "jetty.thread.limit", "jetty.session.count")
      val observed = reader.collectAllMetrics().associateBy { it.name }
      assertThat(observed.getValue("jetty.thread.count").instrumentationScopeInfo.name).isEqualTo("misk.jetty")
      assertThat(observed.getValue("jetty.thread.limit").longSumData.points.single().value).isEqualTo(10)
      assertThat(reader.collectAllMetrics().count { it.name == "jetty.thread.count" }).isEqualTo(1)
      assertThat(observed.getValue("jetty.requests").longSumData.points.single().value).isEqualTo(1)
      running.stopAsync().awaitTerminated()
      val afterStop = reader.collectAllMetrics().map { it.name }
      assertThat(afterStop).noneMatch { it.startsWith("jetty.thread.") }.contains("jetty.requests")
    } finally {
      observer?.takeIf { it.isRunning }?.stopAsync()?.awaitTerminated()
      server.stop()
      provider.close()
    }
  }

  private companion object {
    val QUEUED_THREAD_POOLS = ObjectName("org.eclipse.jetty.util.thread:context=*,type=queuedthreadpool,id=*")
  }

  /**
   * Jetty 12 counts requests and dispatches before handling, but counts a response in `onComplete`, which can run after
   * the client has read the whole response.
   */
  private fun awaitResponses2xx(statistics: StatisticsHandler, expected: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (statistics.responses2xx < expected && System.nanoTime() < deadline) Thread.sleep(10)
    assertThat(statistics.responses2xx).isEqualTo(expected)
  }

  private fun awaitJmxMetrics(reader: InMemoryMetricReader, names: Set<String>): Map<String, MetricData> {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
      val jmx =
        reader
          .collectAllMetrics()
          .filter { it.instrumentationScopeInfo.name == "io.opentelemetry.jmx" }
          .associateBy { it.name }
      if (jmx.keys.containsAll(names)) return jmx
      Thread.sleep(100)
    }
    val jmx =
      reader
        .collectAllMetrics()
        .filter { it.instrumentationScopeInfo.name == "io.opentelemetry.jmx" }
        .associateBy { it.name }
    assertThat(jmx.keys).containsAll(names)
    return jmx
  }
}
