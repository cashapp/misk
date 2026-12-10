package misk.jdbc

import com.google.inject.Guice
import misk.MiskTestingServiceModule
import misk.ServiceGraphBuilderMetadata
import misk.database.StartDatabaseService
import misk.environment.DeploymentModule
import misk.inject.keyOf
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import wisp.deployment.TESTING

internal class JdbcModuleStartupTest {
  @Test
  fun `writer and reader pings wait for database provisioning`() {
    val config = DataSourceConfig(type = DataSourceType.POSTGRESQL, database = "movies")
    val injector =
      Guice.createInjector(
        DeploymentModule(TESTING),
        MiskTestingServiceModule(),
        JdbcModule(Movies::class, config, Movies2::class, config, installSchemaMigrator = false),
      )

    val graph = injector.getInstance(ServiceGraphBuilderMetadata::class.java)
    val databaseStartup = keyOf<StartDatabaseService>(Movies::class)
    val writerPing = keyOf<PingDatabaseService>(Movies::class)
    val readerPing = keyOf<PingDatabaseService>(Movies2::class)
    assertThat(graph.dependencyMap[databaseStartup.toString()]).contains(writerPing.toString(), readerPing.toString())
  }
}
