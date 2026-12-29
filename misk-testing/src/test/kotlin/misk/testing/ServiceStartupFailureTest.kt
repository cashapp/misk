package misk.testing

import com.google.common.util.concurrent.AbstractIdleService
import jakarta.inject.Inject
import jakarta.inject.Singleton
import misk.ServiceManagerModule
import misk.ServiceModule
import misk.inject.KAbstractModule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.junit.platform.launcher.listeners.TestExecutionSummary

class ServiceStartupFailureTest {
  @Test
  fun `a service that fails to start fails the test with its own error`() {
    val summary = runFixture(FailingServiceFixture::class.java)

    assertThat(fixtureBodyRan).isFalse()
    assertThat(summary.failures.single().exception).isInstanceOf(StartupFailure::class.java).hasMessage("boom")
  }

  // The failure happens in MiskTestExtension before the test body runs, so only a launcher run can observe it.
  private fun runFixture(fixture: Class<*>): TestExecutionSummary {
    val listener = SummaryGeneratingListener()
    System.setProperty(FIXTURE_PROPERTY, "true")
    try {
      LauncherFactory.create()
        .execute(LauncherDiscoveryRequestBuilder.request().selectors(selectClass(fixture)).build(), listener)
    } finally {
      System.clearProperty(FIXTURE_PROPERTY)
    }
    return listener.summary
  }

  @MiskTest(startService = true)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class FailingServiceFixture {
    @MiskTestModule val module = FailingServiceModule()

    @Test
    fun `does not use the service`() {
      fixtureBodyRan = true
    }
  }

  class FailingServiceModule : KAbstractModule() {
    override fun configure() {
      install(ServiceManagerModule())
      install(ServiceModule<FailingService>())
    }
  }

  @Singleton
  class FailingService @Inject constructor() : AbstractIdleService() {
    override fun startUp() = throw StartupFailure("boom")

    override fun shutDown() {}
  }

  class StartupFailure(message: String) : Exception(message)

  companion object {
    private const val FIXTURE_PROPERTY = "misk.testing.serviceStartupFailureFixture"
    private var fixtureBodyRan = false
  }
}
