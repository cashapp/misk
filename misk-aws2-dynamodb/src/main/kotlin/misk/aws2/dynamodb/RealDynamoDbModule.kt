package misk.aws2.dynamodb

import com.google.inject.Injector
import com.google.inject.Provider
import jakarta.inject.Inject
import java.net.URI
import java.time.Duration
import kotlin.reflect.KClass
import misk.ReadyService
import misk.ServiceModule
import misk.cloud.aws.AwsRegion
import misk.inject.KAbstractModule
import misk.inject.asSingleton
import misk.inject.keyOf
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.retry.RetryMode
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.retries.api.BackoffStrategy
import software.amazon.awssdk.retries.api.RetryStrategy
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClientBuilder

/**
 * Install this module to have access to a DynamoDbClient.
 *
 * This module supports multiple installations with different qualifiers:
 * ```
 * install(RealDynamoDbModule(
 *   qualifier = PrimaryDynamoDb::class,
 *   clientOverrideConfig = primaryConfig
 * ))
 * install(RealDynamoDbModule(
 *   qualifier = SecondaryDynamoDb::class,
 *   clientOverrideConfig = secondaryConfig
 * ))
 *
 * // Usage:
 * class MyService @Inject constructor(
 *   @PrimaryDynamoDb val primaryDb: DynamoDbClient,
 *   @SecondaryDynamoDb val secondaryDb: DynamoDbClient
 * )
 * ```
 */
open class RealDynamoDbModule
@JvmOverloads
constructor(
  private val qualifier: KClass<out Annotation>? = null,
  private val clientOverrideConfig: ClientOverrideConfiguration = ClientOverrideConfiguration.builder().build(),
  private val requiredTables: List<RequiredDynamoDbTable> = listOf(),
  private val endpointOverride: URI? = null,
) : KAbstractModule() {
  // Backward-compatible constructor (unqualified)
  @JvmOverloads
  constructor(
    clientOverrideConfig: ClientOverrideConfiguration,
    requiredTables: List<RequiredDynamoDbTable> = listOf(),
    endpointOverride: URI? = null,
  ) : this(null, clientOverrideConfig, requiredTables, endpointOverride)

  override fun configure() {
    requireBinding<AwsCredentialsProvider>()
    requireBinding<AwsRegion>()

    bind(keyOf<DynamoDbClient>(qualifier))
      .toProvider(
        object : Provider<DynamoDbClient> {
          @Inject lateinit var awsRegion: AwsRegion
          @Inject lateinit var awsCredentialsProvider: AwsCredentialsProvider

          override fun get(): DynamoDbClient = createDynamoDbClient(awsRegion, awsCredentialsProvider)
        }
      )
      .asSingleton()

    bind(keyOf<DynamoDbStreamsClient>(qualifier))
      .toProvider(
        object : Provider<DynamoDbStreamsClient> {
          @Inject lateinit var awsRegion: AwsRegion
          @Inject lateinit var awsCredentialsProvider: AwsCredentialsProvider

          override fun get(): DynamoDbStreamsClient = createDynamoDbStreamsClient(awsRegion, awsCredentialsProvider)
        }
      )
      .asSingleton()

    bind(keyOf<List<RequiredDynamoDbTable>>(qualifier)).toInstance(requiredTables)

    bind(keyOf<RealDynamoDbService>(qualifier))
      .toProvider(
        object : Provider<RealDynamoDbService> {
          @Inject lateinit var injector: Injector

          override fun get(): RealDynamoDbService =
            RealDynamoDbService(injector = injector, requiredTables = requiredTables, qualifier = qualifier)
        }
      )
      .asSingleton()

    bind(keyOf<DynamoDbService>(qualifier)).to(keyOf<RealDynamoDbService>(qualifier))
    install(ServiceModule<DynamoDbService>(qualifier).enhancedBy<ReadyService>())
  }

  private fun createDynamoDbClient(
    awsRegion: AwsRegion,
    awsCredentialsProvider: AwsCredentialsProvider,
  ): DynamoDbClient {
    val builder =
      DynamoDbClient.builder()
        .region(Region.of(awsRegion.name))
        .credentialsProvider(awsCredentialsProvider)
        .overrideConfiguration(withLegacyRetryDefault(clientOverrideConfig, legacyDynamoDbRetryStrategy()))
    if (endpointOverride != null) {
      builder.endpointOverride(endpointOverride)
    }
    configureClient(builder)
    return builder.build()
  }

  private fun createDynamoDbStreamsClient(
    awsRegion: AwsRegion,
    awsCredentialsProvider: AwsCredentialsProvider,
  ): DynamoDbStreamsClient {
    val builder =
      DynamoDbStreamsClient.builder()
        .region(Region.of(awsRegion.name))
        .credentialsProvider(awsCredentialsProvider)
        .overrideConfiguration(
          withLegacyRetryDefault(clientOverrideConfig, AwsRetryStrategy.forRetryMode(RetryMode.LEGACY))
        )
    if (endpointOverride != null) {
      builder.endpointOverride(endpointOverride)
    }
    configureClient(builder)
    return builder.build()
  }

  open fun configureClient(builder: DynamoDbClientBuilder) {}

  open fun configureClient(builder: DynamoDbStreamsClientBuilder) {}
}

/**
 * Returns [config] with [legacyStrategy] when nothing else picks a retry mode.
 *
 * AWS SDK 2.58.0 changed the default retry mode from legacy to standard, which cuts DynamoDB from nine attempts to four
 * and other clients, including DynamoDB Streams, from four to three. Keeping legacy as the default means an SDK upgrade
 * doesn't change how these clients retry. A retry setting in [config], the `aws.retryMode` system property, the
 * `AWS_RETRY_MODE` environment variable or the profile's `retry_mode` still applies.
 *
 * [legacyStrategy] must be the strategy the SDK picks for the client in legacy mode. Setting `RetryMode.LEGACY` on the
 * client instead would give DynamoDB the generic legacy strategy, which allows only four attempts.
 */
@Suppress("DEPRECATION") // retryPolicy() is deprecated, but callers may still set it.
internal fun withLegacyRetryDefault(
  config: ClientOverrideConfiguration,
  legacyStrategy: RetryStrategy,
): ClientOverrideConfiguration {
  if (
    config.retryMode().isPresent ||
      config.retryStrategy().isPresent ||
      config.retryPolicy().isPresent ||
      config.retryStrategyConfigurator().isPresent
  ) {
    return config
  }
  val resolver = RetryMode.resolver().defaultRetryMode(RetryMode.LEGACY)
  config.defaultProfileFileSupplier().ifPresent { resolver.profileFile(it) }
  config.defaultProfileName().ifPresent { resolver.profileName(it) }
  if (resolver.resolve() != RetryMode.LEGACY) return config
  return config.toBuilder().retryStrategy(legacyStrategy).build()
}

/** The SDK's legacy DynamoDB strategy: nine attempts with exponential backoff from 25 ms, capped at 20 seconds. */
internal fun legacyDynamoDbRetryStrategy(): RetryStrategy =
  AwsRetryStrategy.forRetryMode(RetryMode.LEGACY)
    .toBuilder()
    .maxAttempts(LEGACY_DYNAMODB_MAX_ATTEMPTS)
    .backoffStrategy(BackoffStrategy.exponentialDelay(LEGACY_DYNAMODB_BASE_DELAY, LEGACY_MAX_BACKOFF))
    .build()

private const val LEGACY_DYNAMODB_MAX_ATTEMPTS = 9
private val LEGACY_DYNAMODB_BASE_DELAY = Duration.ofMillis(25)
private val LEGACY_MAX_BACKOFF = Duration.ofSeconds(20)
