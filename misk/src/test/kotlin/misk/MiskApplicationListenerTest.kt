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
    val app =
      MiskApplication(
        MiskTestingServiceModule(),
        object : KAbstractModule() {
          override fun configure() {
            bind<WebConfig>().toInstance(WebConfig(port = 0, disable_jetty = true))
            multibind<ServiceManager.Listener>().toInstance(recorder)
            multibind<MiskApplicationListener>().toInstance(recorder)
          }
        },
      )

    app.start().stop()

    assertThat(recorder.applicationStoppedLatch.await(10, TimeUnit.SECONDS)).isTrue()
    assertThat(recorder.events)
      .containsExactly("services healthy", "application started", "services stopped", "application stopped")
  }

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
