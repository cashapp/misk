package misk.cloud.gcp.spanner

import com.google.api.gax.retrying.RetrySettings
import com.google.auth.oauth2.ServiceAccountCredentials
import com.google.cloud.NoCredentials
import com.google.cloud.spanner.Spanner
import com.google.cloud.spanner.SpannerOptions
import com.google.common.util.concurrent.AbstractIdleService
import com.google.inject.Provider
import jakarta.inject.Inject
import jakarta.inject.Singleton
import misk.ReadyService
import misk.ServiceModule
import misk.inject.KAbstractModule
import misk.logging.getLogger
import org.threeten.bp.Duration

/**
 * [GoogleSpannerModule] provides a Google Spanner client for your app.
 *
 * For testing, install the emulator
 */
class GoogleSpannerModule(private val spannerConfig: SpannerConfig) : KAbstractModule() {
  override fun configure() {
    bind<SpannerConfig>().toInstance(spannerConfig)
    // The client is built when GoogleSpannerService starts, because building it can already connect to Spanner.
    bind<Spanner>().toProvider(GoogleSpannerService::class.java)
    install(ServiceModule<GoogleSpannerService>().enhancedBy<ReadyService>())
  }

  /** Builds a new client from [config]. Prefer injecting [Spanner], which [GoogleSpannerService] manages. */
  fun provideCloudSpanner(config: SpannerConfig): Spanner {
    val credentials =
      config.credentials
        ?: if (config.emulator.enabled) NoCredentials.getInstance()
        else ServiceAccountCredentials.getApplicationDefault()

    val retrySettings = RetrySettings.newBuilder()

    config.max_attempts?.let { retrySettings.setMaxAttempts(it) }
    config.total_timeout_s?.let { retrySettings.setTotalTimeout(Duration.ofSeconds(it)) }
    config.initial_retry_delay_ms?.let { retrySettings.setInitialRetryDelay(Duration.ofMillis(it)) }
    config.initial_rpc_timeout_s?.let { retrySettings.setInitialRpcTimeout(Duration.ofSeconds(it)) }
    config.max_retry_delay_s?.let { retrySettings.setMaxRetryDelay(Duration.ofSeconds(it)) }
    config.max_rpc_timeout_s?.let { retrySettings.setMaxRpcTimeout(Duration.ofSeconds(it)) }
    config.rpc_timeout_multipler?.let { retrySettings.setRpcTimeoutMultiplier(it) }
    config.retry_delay_multiplier?.let { retrySettings.setRetryDelayMultiplier(it) }

    var builder = SpannerOptions.newBuilder().setProjectId(config.project_id)

    builder.spannerStubSettingsBuilder.executeSqlSettings().setRetrySettings(retrySettings.build())

    if (config.emulator.enabled) {
      builder =
        builder
          .setCredentials(NoCredentials.getInstance())
          .setEmulatorHost("${config.emulator.hostname}:${config.emulator.port}")
    } else {
      builder = builder.setCredentials(credentials)
    }

    return builder.build().service
  }
}

/** Owns the [Spanner] client: builds it on start up and closes it on shut down. */
@Singleton
class GoogleSpannerService @Inject constructor(private val config: SpannerConfig) :
  AbstractIdleService(), Provider<Spanner> {
  companion object {
    private val log = getLogger<GoogleSpannerService>()
  }

  @Volatile private var spanner: Spanner? = null

  override fun get(): Spanner = spanner ?: error("Spanner client not created: did you forget to start the service?")

  override fun startUp() {
    val client = GoogleSpannerModule(config).provideCloudSpanner(config)
    spanner = client
    log.info { "Spanner client initialized for project ${client.options.projectId}." }
  }

  override fun shutDown() {
    spanner?.close()
    log.info { "Spanner client sessions safely terminated." }
  }
}
