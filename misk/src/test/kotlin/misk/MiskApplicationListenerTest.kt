package misk

import com.google.common.util.concurrent.ServiceManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import misk.inject.KAbstractModule
import misk.web.WebConfig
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
}
