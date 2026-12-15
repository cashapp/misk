package misk.aws2.dynamodb

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.SdkClient
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.retry.RetryMode
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient

class DefaultRetryModeTest {
  @AfterEach
  fun clearSystemProperty() {
    System.clearProperty(RETRY_MODE_PROPERTY)
  }

  @Test
  fun `DynamoDB defaults to the SDK's legacy DynamoDB attempts`() {
    val config = withLegacyRetryDefault(emptyConfig(), legacyDynamoDbRetryStrategy())

    assertThat(maxAttempts(DynamoDbClient.builder(), config))
      .isEqualTo(9)
      .isEqualTo(sdkLegacyMaxAttempts(DynamoDbClient.builder()))
  }

  @Test
  fun `DynamoDB Streams defaults to the SDK's generic legacy attempts`() {
    val config = withLegacyRetryDefault(emptyConfig(), AwsRetryStrategy.forRetryMode(RetryMode.LEGACY))

    assertThat(maxAttempts(DynamoDbStreamsClient.builder(), config))
      .isEqualTo(4)
      .isEqualTo(sdkLegacyMaxAttempts(DynamoDbStreamsClient.builder()))
  }

  @Test
  fun `keeps a retry mode set on the client`() {
    val configured = ClientOverrideConfiguration.builder().retryStrategy(RetryMode.STANDARD).build()

    assertThat(withLegacyRetryDefault(configured, legacyDynamoDbRetryStrategy())).isSameAs(configured)
  }

  @Test
  fun `keeps a retry strategy set on the client`() {
    val configured = ClientOverrideConfiguration.builder().retryStrategy { it.maxAttempts(2) }.build()

    assertThat(withLegacyRetryDefault(configured, legacyDynamoDbRetryStrategy())).isSameAs(configured)
  }

  @Test
  fun `uses the retry mode system property`() {
    System.setProperty(RETRY_MODE_PROPERTY, "standard")

    val configured = emptyConfig()

    assertThat(withLegacyRetryDefault(configured, legacyDynamoDbRetryStrategy())).isSameAs(configured)
  }

  private fun emptyConfig(): ClientOverrideConfiguration = ClientOverrideConfiguration.builder().build()

  private fun <B : AwsClientBuilder<B, C>, C : SdkClient> sdkLegacyMaxAttempts(builder: B): Int {
    System.setProperty(RETRY_MODE_PROPERTY, "legacy")
    try {
      return maxAttempts(builder, emptyConfig())
    } finally {
      System.clearProperty(RETRY_MODE_PROPERTY)
    }
  }

  private fun <B : AwsClientBuilder<B, C>, C : SdkClient> maxAttempts(
    builder: B,
    config: ClientOverrideConfiguration,
  ): Int =
    builder
      .region(Region.US_WEST_2)
      .credentialsProvider(AnonymousCredentialsProvider.create())
      .overrideConfiguration(config)
      .build()
      .use { it.serviceClientConfiguration().overrideConfiguration().retryStrategy().get().maxAttempts() }

  private companion object {
    const val RETRY_MODE_PROPERTY = "aws.retryMode"
  }
}
