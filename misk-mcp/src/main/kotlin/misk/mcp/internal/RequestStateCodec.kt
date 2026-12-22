package misk.mcp.internal

import com.google.crypto.tink.Mac
import java.security.GeneralSecurityException
import java.time.Clock
import java.util.Base64
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import misk.mcp.McpJson

/**
 * Signs and verifies the `requestState` of input-required results. A client must echo the state unchanged, so it can
 * only replay it, and only on the same request by the same principal (the [binding]) before it expires.
 *
 * Tink's MAC holds its key in memory and only hashes, so it runs on the request's thread without blocking it.
 */
internal class RequestStateCodec(private val mac: Mac, private val clock: Clock) {
  fun seal(state: JsonElement, binding: String): String {
    val payload =
      buildJsonObject {
          put(EXPIRES_AT, clock.millis() + TTL_MS)
          put(BINDING, binding)
          put(STATE, state)
        }
        .toString()
        .toByteArray(Charsets.UTF_8)
    return "${encoder.encodeToString(payload)}.${encoder.encodeToString(mac.computeMac(payload))}"
  }

  fun open(token: String, binding: String): RequestState {
    val malformed = RequestState.Invalid("is malformed")
    val (payload, tag) =
      token.split('.').takeIf { it.size == 2 }?.map { decode(it) ?: return malformed } ?: return malformed
    try {
      mac.verifyMac(tag, payload)
    } catch (e: GeneralSecurityException) {
      return RequestState.Invalid("has an invalid signature")
    }
    // The signature proves that this server wrote the payload, so it parses
    val fields = McpJson.parseToJsonElement(String(payload, Charsets.UTF_8)).jsonObject
    return when {
      fields.getValue(EXPIRES_AT).jsonPrimitive.long < clock.millis() -> RequestState.Invalid("has expired")
      fields.getValue(BINDING).jsonPrimitive.content != binding ->
        RequestState.Invalid("belongs to a different request")
      else -> RequestState.Verified(fields.getValue(STATE))
    }
  }

  private fun decode(part: String): ByteArray? =
    try {
      decoder.decode(part)
    } catch (e: IllegalArgumentException) {
      null
    }

  companion object {
    val TTL_MS = 10.minutes.inWholeMilliseconds

    private const val EXPIRES_AT = "exp"
    private const val BINDING = "bind"
    private const val STATE = "state"

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
  }
}

/** The `requestState` a client echoed: the state this server sealed, or why it can't be trusted. */
internal sealed interface RequestState {
  class Verified(val state: JsonElement) : RequestState

  class Invalid(val reason: String) : RequestState
}
