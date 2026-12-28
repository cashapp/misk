package misk

import com.google.common.util.concurrent.AbstractIdleService
import com.google.common.util.concurrent.ServiceManager
import jakarta.inject.Inject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import misk.inject.KAbstractModule
import misk.inject.getInstance
import misk.web.WebConfig
import misk.web.WebTestingModule
import misk.web.jetty.JettyService
import okhttp3.HttpUrl
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MiskApplicationListenerTest {
  @Test
  fun `listeners hear the application start once every service runs and stop once every service has terminated`() {
    val recorder = Recorder()

    application(recorder).start().stop()

    assertThat(recorder.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(recorder.events)
      .containsExactly("application started, services [RUNNING]", "application stopped, services [TERMINATED]")
  }

  @Test
  fun `a listener that throws doesn't stop the application or the other listeners`() {
    val recorder = Recorder()
    val throwing =
      object : MiskApplicationListener {
        override fun applicationStarted() = throw IllegalStateException("started")

        override fun applicationStopped() = throw IllegalStateException("stopped")
      }

    // Bound first, so it's called before the recorder.
    val running = application(throwing, recorder).start()
    running.stop()

    assertThat(recorder.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(recorder.events)
      .containsExactly("application started, services [RUNNING]", "application stopped, services [TERMINATED]")
  }

  @Test
  fun `applicationStopped arrives after Jetty stops serving`() {
    // With a shutdown sleep and no dedicated health instance, Jetty keeps serving after the services stop, until
    // MiskApplication stops it.
    val probe = JettyProbe()
    val app =
      MiskApplication(
        WebTestingModule(WebTestingModule.TESTING_WEB_CONFIG.copy(shutdown_sleep_ms = 200)),
        object : KAbstractModule() {
          override fun configure() {
            bind<JettyProbe>().toInstance(probe)
            // Jetty depends on ReadyService and ReadyService enhances the probe, so the probe stops after JettyService.
            install(ServiceModule<JettyProbe>().enhancedBy<ReadyService>())
            multibind<MiskApplicationListener>().toInstance(probe)
          }
        },
      )
    val running = app.start()
    probe.jettyUrl = app.injector.getInstance<JettyService>().httpServerUrl
    running.stop()

    assertThat(probe.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(probe.servingAfterJettyServiceStopped).isTrue()
    assertThat(probe.servingWhenApplicationStopped).isFalse()
  }

  private fun application(vararg listeners: MiskApplicationListener) =
    MiskApplication(
      MiskTestingServiceModule(),
      object : KAbstractModule() {
        override fun configure() {
          bind<WebConfig>().toInstance(WebConfig(port = 0, disable_jetty = true))
          for (listener in listeners) {
            multibind<MiskApplicationListener>().toInstance(listener)
          }
        }
      },
    )

  /**
   * Records the services' states, not Guava's [ServiceManager.Listener] callbacks: Guava calls those on a service's
   * thread after it releases waiters such as `MiskApplication`, so their order relative to this listener isn't fixed.
   */
  private class Recorder : MiskApplicationListener {
    @Inject lateinit var serviceManager: ServiceManager
    val events = CopyOnWriteArrayList<String>()
    val applicationStoppedLatch = CountDownLatch(1)

    override fun applicationStarted() {
      events += "application started, services ${serviceStates()}"
    }

    override fun applicationStopped() {
      events += "application stopped, services ${serviceStates()}"
      applicationStoppedLatch.countDown()
    }

    private fun serviceStates() = serviceManager.servicesByState().keySet()
  }

  /**
   * Records whether Jetty accepts connections after JettyService stops and when the application stops. It samples the
   * first from its own [shutDown], before the services finish stopping, so the sample can't race Jetty's stop.
   */
  private class JettyProbe : AbstractIdleService(), MiskApplicationListener {
    @Volatile var jettyUrl: HttpUrl? = null
    @Volatile var servingAfterJettyServiceStopped: Boolean? = null
    @Volatile var servingWhenApplicationStopped: Boolean? = null
    val applicationStoppedLatch = CountDownLatch(1)

    override fun startUp() {}

    override fun shutDown() {
      servingAfterJettyServiceStopped = acceptsConnections()
    }

    override fun applicationStopped() {
      servingWhenApplicationStopped = acceptsConnections()
      applicationStoppedLatch.countDown()
    }

    private fun acceptsConnections(): Boolean {
      val url = checkNotNull(jettyUrl)
      return try {
        Socket().use { it.connect(InetSocketAddress(url.host, url.port), 1_000) }
        true
      } catch (_: IOException) {
        false
      }
    }
  }
}
