package misk

import com.google.common.util.concurrent.AbstractIdleService
import com.google.common.util.concurrent.Service.State
import com.google.common.util.concurrent.ServiceManager
import com.google.inject.Provider
import jakarta.inject.Inject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import misk.environment.DeploymentModule
import misk.inject.KAbstractModule
import misk.inject.getInstance
import misk.inject.toKey
import misk.web.MiskWebModule
import misk.web.WebConfig
import misk.web.WebServerTestingModule
import misk.web.jetty.JettyService
import okhttp3.HttpUrl
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import wisp.deployment.TESTING

internal class MiskApplicationListenerTest {
  @Test
  fun `listeners hear the application start after the services and stop after them`() {
    val recorder = Recorder()

    application(recorder).start().stop()

    assertThat(recorder.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(recorder.events)
      .containsExactly("application started, services healthy: true", "application stopped, services stopped: true")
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
      .contains("application started, services healthy: true", "application stopped, services stopped: true")
  }

  @Test
  fun `applicationStopped arrives after Jetty stops serving`() {
    // With a shutdown sleep and no dedicated health instance, Jetty keeps serving after JettyService stops, until
    // MiskApplication stops it. Jetty depends on the probe, so the probe stops after JettyService and before that.
    val probe = JettyProbe()
    val app =
      MiskApplication(
        DeploymentModule(TESTING),
        MiskWebModule(
          WebServerTestingModule.TESTING_WEB_CONFIG.copy(shutdown_sleep_ms = 200, override_shutdown_idle_timeout = 10),
          jettyDependsOn = listOf(JettyProbe::class.toKey()),
        ),
        MiskTestingServiceModule(),
        object : KAbstractModule() {
          override fun configure() {
            bind<JettyProbe>().toInstance(probe)
            install(ServiceModule<JettyProbe>())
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
   * Records the service state at each application event. ServiceManager.Listener callbacks can't be used for ordering:
   * Guava can run them on the service's thread after awaitHealthy() and awaitStopped() have returned.
   */
  private class Recorder : MiskApplicationListener {
    @Inject lateinit var serviceManager: Provider<ServiceManager>
    val events = CopyOnWriteArrayList<String>()
    val applicationStoppedLatch = CountDownLatch(1)

    override fun applicationStarted() {
      events += "application started, services healthy: ${serviceManager.get().isHealthy}"
    }

    override fun applicationStopped() {
      val states = serviceManager.get().servicesByState().keySet()
      events += "application stopped, services stopped: ${states.all { it == State.TERMINATED || it == State.FAILED }}"
      applicationStoppedLatch.countDown()
    }
  }

  /** Records whether Jetty accepts connections after JettyService stops and when the application stops. */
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
