package misk.web.exceptions

import com.squareup.wire.GrpcStatus
import misk.exceptions.NotFoundException
import misk.exceptions.ResourceUnavailableException
import misk.exceptions.WebActionException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.slf4j.event.Level

internal class WebActionExceptionMapperTest {

  @Test
  fun clientExceptionLoggingLevel() {
    val config = ActionExceptionLogLevelConfig(client_error_level = Level.INFO)
    val mapper = WebActionExceptionMapper(config)
    assertThat(mapper.loggingLevel(NotFoundException())).isEqualTo(Level.INFO)
  }

  @Test
  fun serverExceptionLoggingLevel() {
    val config = ActionExceptionLogLevelConfig(server_error_level = Level.INFO)
    val mapper = WebActionExceptionMapper(config)
    assertThat(mapper.loggingLevel(ResourceUnavailableException())).isEqualTo(Level.INFO)
  }

  @Test
  fun clientExceptionWithGrpcStatusLoggingLevel() {
    val config = ActionExceptionLogLevelConfig(client_error_level = Level.INFO, server_error_level = Level.ERROR)
    val mapper = WebActionExceptionMapper(config)
    val exception = WebActionException(429, "body", "message", grpcStatus = GrpcStatus.RESOURCE_EXHAUSTED)
    assertThat(mapper.loggingLevel(exception)).isEqualTo(Level.INFO)
    assertThat(mapper.isError(exception)).isTrue()
  }

  @Test
  fun serverExceptionWithGrpcStatusLoggingLevel() {
    val config = ActionExceptionLogLevelConfig(client_error_level = Level.INFO, server_error_level = Level.ERROR)
    val mapper = WebActionExceptionMapper(config)
    val exception = WebActionException(500, "body", "message", grpcStatus = GrpcStatus.INTERNAL)
    assertThat(mapper.loggingLevel(exception)).isEqualTo(Level.ERROR)
    assertThat(mapper.isError(exception)).isTrue()
  }
}
