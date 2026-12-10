package misk

import com.google.common.util.concurrent.AbstractIdleService
import com.google.common.util.concurrent.Service.State
import com.google.common.util.concurrent.ServiceManager
import com.google.inject.Provider
import jakarta.inject.Inject
import jakarta.inject.Singleton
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
  fun `listeners hear the application start after the services and stop after them`() {
    val recorder = Recorder()

    application(recorder).start().stop()

    assertThat(recorder.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(recorder.events).containsExactly("application started", "application stopped")
    assertThat(recorder.servicesHealthyWhenStarted).isTrue()
    assertThat(recorder.servicesTerminatedWhenStopped).isTrue()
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
    assertThat(recorder.events).contains("application started", "application stopped")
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
            install(ServiceModule<JettyServingAfterServicesStop>())
            multibind<MiskApplicationListener>().toInstance(probe)
          }
        },
      )
    val running = app.start()
    probe.jettyUrl = app.injector.getInstance<JettyService>().httpServerUrl
    running.stop()

    assertThat(probe.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(app.injector.getInstance<JettyServingAfterServicesStop>().serving).isTrue()
    assertThat(probe.servingWhenApplicationStopped).isFalse()
  }

  private fun application(vararg listeners: MiskApplicationListener) =
    MiskApplication(
      MiskTestingServiceModule(),
      object : KAbstractModule() {
        override fun configure() {
          bind<WebConfig>().toInstance(WebConfig(port = 0, disable_jetty = true))
          for (listener in listeners) multibind<MiskApplicationListener>().toInstance(listener)
        }
      },
    )

  /**
   * Records the services' state when each event arrives. A [ServiceManager.Listener] can't stand in for the services:
   * Guava calls it on a service's thread, after `awaitHealthy()` and `awaitStopped()` may already have returned.
   */
  private class Recorder : MiskApplicationListener {
    @Inject lateinit var serviceManager: Provider<ServiceManager>
    val events = CopyOnWriteArrayList<String>()
    @Volatile var servicesHealthyWhenStarted: Boolean? = null
    @Volatile var servicesTerminatedWhenStopped: Boolean? = null
    val applicationStoppedLatch = CountDownLatch(1)

    override fun applicationStarted() {
      servicesHealthyWhenStarted = serviceManager.get().isHealthy
      events += "application started"
    }

    override fun applicationStopped() {
      servicesTerminatedWhenStopped = serviceManager.get().servicesByState().keySet().all { it == State.TERMINATED }
      events += "application stopped"
      applicationStoppedLatch.countDown()
    }
  }

  /** Records whether Jetty accepts connections when the application stops. */
  private class JettyProbe : MiskApplicationListener {
    @Volatile var jettyUrl: HttpUrl? = null
    @Volatile var servingWhenApplicationStopped: Boolean? = null
    val applicationStoppedLatch = CountDownLatch(1)

    override fun applicationStopped() {
      servingWhenApplicationStopped = acceptsConnections(checkNotNull(jettyUrl))
      applicationStoppedLatch.countDown()
    }
  }
}

/**
 * Checks Jetty once [JettyService] has stopped. This service is still stopping then, so the check comes before
 * MiskApplication stops Jetty, which waits for every service to stop.
 */
@Singleton
internal class JettyServingAfterServicesStop @Inject constructor(private val jettyService: JettyService) :
  AbstractIdleService() {
  @Volatile var serving: Boolean? = null

  override fun startUp() {}

  override fun shutDown() {
    jettyService.awaitTerminated()
    serving = acceptsConnections(jettyService.httpServerUrl)
  }
}

private fun acceptsConnections(url: HttpUrl): Boolean =
  try {
    Socket().use { it.connect(InetSocketAddress(url.host, url.port), 1_000) }
    true
  } catch (_: IOException) {
    false
  }
