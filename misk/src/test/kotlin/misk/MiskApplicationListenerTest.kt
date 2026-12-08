package misk

import com.google.common.util.concurrent.ServiceManager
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
    assertThat(recorder.events)
      .containsExactly("services healthy", "application started", "services stopped", "application stopped")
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
            multibind<ServiceManager.Listener>().toInstance(probe)
            multibind<MiskApplicationListener>().toInstance(probe)
          }
        },
      )
    val running = app.start()
    probe.jettyUrl = app.injector.getInstance<JettyService>().httpServerUrl
    running.stop()

    assertThat(probe.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(probe.servingWhenServicesStopped).isTrue()
    assertThat(probe.servingWhenApplicationStopped).isFalse()
  }

  private fun application(vararg listeners: MiskApplicationListener) =
    MiskApplication(
      MiskTestingServiceModule(),
      object : KAbstractModule() {
        override fun configure() {
          bind<WebConfig>().toInstance(WebConfig(port = 0, disable_jetty = true))
          for (listener in listeners) {
            if (listener is ServiceManager.Listener) multibind<ServiceManager.Listener>().toInstance(listener)
            multibind<MiskApplicationListener>().toInstance(listener)
          }
        }
      },
    )

  private class Recorder : ServiceManager.Listener(), MiskApplicationListener {
    val events = CopyOnWriteArrayList<String>()
    val applicationStoppedLatch = CountDownLatch(1)

    override fun healthy() {
      events += "services healthy"
    }

    override fun stopped() {
      events += "services stopped"
    }

    override fun applicationStarted() {
      events += "application started"
    }

    override fun applicationStopped() {
      events += "application stopped"
      applicationStoppedLatch.countDown()
    }
  }

  /** Records whether Jetty accepts connections when the services stop and when the application stops. */
  private class JettyProbe : ServiceManager.Listener(), MiskApplicationListener {
    @Volatile var jettyUrl: HttpUrl? = null
    @Volatile var servingWhenServicesStopped: Boolean? = null
    @Volatile var servingWhenApplicationStopped: Boolean? = null
    val applicationStoppedLatch = CountDownLatch(1)

    override fun stopped() {
      servingWhenServicesStopped = acceptsConnections()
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
