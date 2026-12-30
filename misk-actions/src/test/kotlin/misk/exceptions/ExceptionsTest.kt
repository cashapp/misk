package misk.exceptions

import com.squareup.wire.GrpcStatus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class ExceptionsTest {
  @Test
  fun `requireRequestNotNull throws if value is null`() {
    var exception: BadRequestException? = null
    try {
      @Suppress("IMPLICIT_NOTHING_TYPE_ARGUMENT_IN_RETURN_POSITION") requireRequestNotNull(null) { "lazy message" }
    } catch (e: BadRequestException) {
      exception = e
    }

    assertNotNull(exception)
    assertEquals("lazy message", exception.message)
  }

  @Test
  fun `requireRequestNotNull returns non-null value and contractually implies value is non-null`() {
    // don't let the kotlin compiler infer this is non-null
    val value: String? =
      lazy {
          if (true) {
            "value"
          } else {
            null
          }
        }
        .value

    val theValue = requireRequestNotNull(value) { "message" }
    assertEquals("value", theValue)

    // note: this is not value!!.length - the contract from the check implies this is non-null
    assertEquals("value".length, value.length)
  }

  @Test
  fun `client error with explicit grpc status is classified by http code`() {
    val tooManyRequests = WebActionException(429, "body", "message", grpcStatus = GrpcStatus.RESOURCE_EXHAUSTED)
    assertTrue(tooManyRequests.isClientError)
    assertFalse(tooManyRequests.isServerError)

    val conflict = WebActionException(409, "body", "message", grpcStatus = GrpcStatus.ABORTED)
    assertTrue(conflict.isClientError)
    assertFalse(conflict.isServerError)
  }

  @Test
  fun `server error with explicit grpc status is classified by http code`() {
    val internal = WebActionException(500, "body", "message", grpcStatus = GrpcStatus.INTERNAL)
    assertTrue(internal.isServerError)
    assertFalse(internal.isClientError)
  }

  @Test
  fun `error without grpc status is classified by http code`() {
    val notFound = NotFoundException()
    assertTrue(notFound.isClientError)
    assertFalse(notFound.isServerError)

    val unavailable = ResourceUnavailableException()
    assertTrue(unavailable.isServerError)
    assertFalse(unavailable.isClientError)
  }
}
