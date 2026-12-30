package misk.redis.lettuce.standalone

import com.google.inject.Module
import io.lettuce.core.AclSetuserArgs
import io.lettuce.core.RedisClient
import io.lettuce.core.api.sync.RedisCommands
import jakarta.inject.Inject
import kotlin.test.assertEquals
import misk.MiskTestingServiceModule
import misk.environment.DeploymentModule
import misk.inject.KAbstractModule
import misk.redis.lettuce.RedisConfig
import misk.redis.lettuce.RedisModule
import misk.redis.lettuce.RedisNodeConfig
import misk.redis.lettuce.RedisReplicationGroupConfig
import misk.redis.lettuce.redisPort
import misk.redis.lettuce.redisUri
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import wisp.deployment.TESTING

@MiskTest(startService = true)
internal class RedisStandaloneModuleAuthUsernameTest {

  @MiskTestModule
  private val module: Module =
    object : KAbstractModule() {
      override fun configure() {
        install(
          RedisModule.create(
            config =
              RedisConfig(
                mapOf(
                  "test-group-001" to
                    RedisReplicationGroupConfig(
                      writer_endpoint = RedisNodeConfig(hostname = "localhost", port = redisPort),
                      redis_auth_password = PASSWORD,
                      use_ssl = false,
                      redis_auth_username = USERNAME,
                    )
                )
              )
          )
        )
        install(MiskTestingServiceModule())
        install(DeploymentModule(TESTING))
      }
    }

  @Inject lateinit var readWriteConnectionProvider: ReadWriteConnectionProvider
  @Inject lateinit var readOnlyConnectionProvider: ReadOnlyConnectionProvider

  @Test
  fun `connections authenticate as the configured ACL user`() {
    assertEquals(USERNAME, readWriteConnectionProvider.withConnectionBlocking { aclWhoami() })
    assertEquals(USERNAME, readOnlyConnectionProvider.withConnectionBlocking { aclWhoami() })
  }

  companion object {
    private const val USERNAME = "misk-lettuce-acl-user"
    private const val PASSWORD = "misk-lettuce-acl-password"

    @JvmStatic
    @BeforeAll
    fun createAclUser() {
      admin { aclSetuser(USERNAME, AclSetuserArgs.Builder.reset().on().addPassword(PASSWORD).allKeys().allCommands()) }
    }

    @JvmStatic
    @AfterAll
    fun deleteAclUser() {
      admin { aclDeluser(USERNAME) }
    }

    private fun admin(block: RedisCommands<String, String>.() -> Unit) {
      val client = RedisClient.create(redisUri("localhost", redisPort))
      try {
        client.connect().use { it.sync().block() }
      } finally {
        client.shutdown()
      }
    }
  }
}
