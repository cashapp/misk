package misk.opentelemetry

import com.google.common.util.concurrent.ServiceManager
import io.opentelemetry.api.OpenTelemetry
import misk.MiskApplicationListener
import misk.inject.KAbstractModule

/**
 * Binds an application-owned [OpenTelemetry] instance for dependency injection.
 *
 * Real processes bind the SDK returned by [initializeOpenTelemetrySdk]; tests can bind [OpenTelemetry.noop] to verify
 * production module graphs without touching global OTel state. Install it as an override to replace any legacy
 * application-provided binding. Keeping initialization outside [configure] ensures Guice module inspection and
 * overrides have no process-global side effects.
 *
 * The module also tells the SDK shutdown hook registered by [initializeOpenTelemetrySdk] when this application has
 * stopped, so the SDK closes only after it finishes draining. Under `MiskApplication` that includes the web and health
 * servers, which stop after the services.
 */
class OpenTelemetryModule(private val openTelemetry: OpenTelemetry) : KAbstractModule() {
  override fun configure() {
    bind<OpenTelemetry>().toInstance(openTelemetry)
    val runningApplicationListener = RunningApplicationListener()
    multibind<ServiceManager.Listener>().toInstance(runningApplicationListener)
    multibind<MiskApplicationListener>().toInstance(runningApplicationListener)
  }
}
