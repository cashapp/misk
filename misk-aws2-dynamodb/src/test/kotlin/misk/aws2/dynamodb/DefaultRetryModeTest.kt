package misk.aws2.dynamodb

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.retry.RetryMode
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient

class DefaultRetryModeTest {
  @AfterEach
  fun clearSystemProperty() {
    System.clearProperty(RETRY_MODE_PROPERTY)
  }

  @Test
  fun `defaults to legacy with nine DynamoDB attempts`() {
    val config = withDefaultRetryMode(ClientOverrideConfiguration.builder().build())

    assertThat(maxAttempts(config)).isEqualTo(9)
  }

  @Test
  fun `keeps a retry mode set on the client`() {
    val configured = ClientOverrideConfiguration.builder().retryStrategy(RetryMode.STANDARD).build()

    assertThat(withDefaultRetryMode(configured)).isSameAs(configured)
  }

  @Test
  fun `keeps a retry strategy set on the client`() {
    val configured = ClientOverrideConfiguration.builder().retryStrategy { it.maxAttempts(2) }.build()

    assertThat(withDefaultRetryMode(configured)).isSameAs(configured)
  }

  @Test
  fun `uses the retry mode system property`() {
    System.setProperty(RETRY_MODE_PROPERTY, "standard")

    val configured = ClientOverrideConfiguration.builder().build()

    assertThat(withDefaultRetryMode(configured)).isSameAs(configured)
  }

  private fun maxAttempts(config: ClientOverrideConfiguration): Int =
    DynamoDbClient.builder()
      .region(Region.US_WEST_2)
      .credentialsProvider(AnonymousCredentialsProvider.create())
      .overrideConfiguration(config)
      .build()
      .use { it.serviceClientConfiguration().overrideConfiguration().retryStrategy().get().maxAttempts() }

  private companion object {
    const val RETRY_MODE_PROPERTY = "aws.retryMode"
  }
}
