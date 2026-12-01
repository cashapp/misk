package misk.redis

import com.google.inject.Guice.createInjector
import misk.MiskTestingServiceModule
import misk.environment.DeploymentModule
import misk.inject.KAbstractModule
import misk.inject.keyOf
import misk.redis.testing.DockerRedis
import misk.testing.MiskTest
import okio.ByteString.Companion.encodeUtf8
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import redis.clients.jedis.ConnectionPoolConfig
import redis.clients.jedis.Jedis
import wisp.deployment.TESTING

@MiskTest
class RedisAuthUsernameTest {
  private val username = "misk-acl-user"
  private val password = "misk-acl-password"

  @BeforeEach
  fun createAclUser() {
    adminJedis().use { it.aclSetUser(username, "reset", "on", ">$password", "~*", "+@all") }
  }

  @AfterEach
  fun deleteAclUser() {
    adminJedis().use { it.aclDelUser(username) }
  }

  @Test
  fun `authenticates as the configured ACL user`() {
    val redis = redis(redis_auth_username = username, redis_auth_password = password)
    redis["hello"] = "world".encodeUtf8()
    assertThat(redis["hello"]?.utf8()).isEqualTo("world")
  }

  @Test
  fun `rejects a wrong password for the configured ACL user`() {
    val redis = redis(redis_auth_username = username, redis_auth_password = "wrong-password")
    assertThatThrownBy { redis["hello"] }.hasStackTraceContaining("WRONGPASS")
  }

  @Test
  fun `authenticates as the default user when the username is blank`() {
    val redis = redis(redis_auth_username = " ", redis_auth_password = "")
    redis["hello"] = "world".encodeUtf8()
    assertThat(redis["hello"]?.utf8()).isEqualTo("world")
  }

  @Test
  fun `fails when the username has no password`() {
    assertThatThrownBy { redis(redis_auth_username = username, redis_auth_password = "")["hello"] }
      .hasStackTraceContaining("redis_auth_username requires a non-blank redis_auth_password")
  }

  private fun redis(redis_auth_username: String, redis_auth_password: String): Redis {
    val config =
      DockerRedis.replicationGroupConfig.copy(
        redis_auth_username = redis_auth_username,
        redis_auth_password = redis_auth_password,
      )
    val module =
      object : KAbstractModule() {
        override fun configure() {
          install(RedisModule(config, ConnectionPoolConfig(), useSsl = false))
          install(MiskTestingServiceModule())
          install(DeploymentModule(TESTING))
        }
      }
    return createInjector(module).getInstance(keyOf<Redis>())
  }

  private fun adminJedis(): Jedis =
    with(DockerRedis.replicationGroupConfig.writer_endpoint) { Jedis(hostname ?: "127.0.0.1", port) }
}
