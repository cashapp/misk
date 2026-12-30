package misk.redis

import misk.config.Config
import misk.config.Redact
import redis.clients.jedis.Protocol

class RedisConfig : java.util.LinkedHashMap<String, RedisReplicationGroupConfig>, Config {
  constructor() : super()

  constructor(m: Map<String, RedisReplicationGroupConfig>) : super(m)
}

data class RedisReplicationGroupConfig
@JvmOverloads
constructor(
  val writer_endpoint: RedisNodeConfig,
  val reader_endpoint: RedisNodeConfig,
  @Redact val redis_auth_password: String,
  val timeout_ms: Int = Protocol.DEFAULT_TIMEOUT,
  val redis_auth_username: String? = null,
)

data class RedisNodeConfig(val hostname: String?, val port: Int)

internal fun aclUsername(username: String?, password: String): String? =
  username
    ?.takeIf { it.isNotBlank() }
    ?.also { require(password.isNotBlank()) { "redis_auth_username requires a non-blank redis_auth_password" } }
