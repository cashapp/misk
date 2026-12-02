package misk.cloud.gcp.spanner

import com.google.cloud.spanner.Spanner
import com.google.inject.util.Modules
import jakarta.inject.Inject
import misk.MiskTestingServiceModule
import misk.containers.ContainerUtil
import misk.environment.DeploymentModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import wisp.deployment.TESTING

/**
 * Spanner SDKs from 6.127.0 probe the emulator while the client is being built. The client is injected into application
 * code, so it is built before any service starts. Nothing here starts the services, so the injected client only exists
 * if the emulator was started before it was built.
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

  @Inject lateinit var spanner: Spanner

  @Test
  fun `the client is built against an emulator that is already running`() {
    assertFalse(spanner.isClosed)
    assertTrue(
      spanner.instanceAdminClient.getInstance(spannerConfig.instance_id).getDatabase(spannerConfig.database).exists()
    )
  }
}
