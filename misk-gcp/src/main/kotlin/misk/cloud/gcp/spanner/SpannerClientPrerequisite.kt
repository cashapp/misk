package misk.cloud.gcp.spanner

/**
 * Something that has to be ready before [GoogleSpannerModule] builds its `Spanner` client.
 *
 * Recent Spanner SDKs probe the emulator while the client is being constructed, not on its first call, so a client
 * built before the emulator is listening fails right there. The client is injected straight into application code, so
 * it is built when the injector or the service manager is, which is before any `Service` has started. A prerequisite
 * therefore runs inside the client's provider, and that is the one point early enough to start an emulator.
 *
 * Bind implementations with `multibind<SpannerClientPrerequisite>()`. `GoogleSpannerEmulatorModule` does this for the
 * emulator. [ensureReady] must be idempotent and thread-safe, since a `Service` can also call it later.
 */
interface SpannerClientPrerequisite {
  /** Blocks until the prerequisite is ready. Throws if it cannot become ready. */
  fun ensureReady()
}
