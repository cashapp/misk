package misk.cloud.gcp.spanner

import com.google.cloud.spanner.Spanner
import com.google.common.util.concurrent.ServiceManager
import com.google.inject.Provider
import com.google.inject.ProvisionException
import com.google.inject.util.Modules
import jakarta.inject.Inject
import java.util.concurrent.TimeUnit
import misk.MiskTestingServiceModule
import misk.containers.ContainerUtil
import misk.environment.DeploymentModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wisp.deployment.TESTING

/**
 * Spanner SDKs from 6.127.0 probe the emulator while the client is being built, so [GoogleSpannerService] builds it on
 * start up and depends on the emulator. This test starts the services itself to check both halves.
 */
@MiskTest(startService = false)
class GoogleSpannerClientOrderingTest {
  private val spannerConfig =
    SpannerConfig(
      project_id = "test-project",
      instance_id = "test-instance",
      database = "test-database",
      emulator =
        SpannerEmulatorConfig(enabled = true, hostname = ContainerUtil.dockerTargetOrLocalHost(), version = "1.4.9"),
    )

  @MiskTestModule
  val module =
    Modules.combine(
      MiskTestingServiceModule(),
      DeploymentModule(TESTING),
      GoogleSpannerEmulatorModule(spannerConfig),
      GoogleSpannerModule(spannerConfig),
    )

  @Inject lateinit var spanner: Provider<Spanner>
  @Inject lateinit var serviceManager: ServiceManager

  @Test
  fun `the client is built once the emulator is running`() {
    assertThat(assertThrows<ProvisionException> { spanner.get() })
      .hasMessageContaining("did you forget to start the service?")

    serviceManager.startAsync().awaitHealthy(60, TimeUnit.SECONDS)
    try {
      val client = spanner.get()
      assertFalse(client.isClosed)
      assertTrue(
        client.instanceAdminClient.getInstance(spannerConfig.instance_id).getDatabase(spannerConfig.database).exists()
      )
    } finally {
      serviceManager.stopAsync().awaitStopped(60, TimeUnit.SECONDS)
    }
  }
}
