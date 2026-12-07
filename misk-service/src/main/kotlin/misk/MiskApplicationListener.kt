package misk

/**
 * Notified by `MiskApplication` at the edges of its whole lifecycle, which extends past the
 * [com.google.common.util.concurrent.ServiceManager]: the health server starts after every service is healthy, and on
 * shutdown the web and health servers stop after every service has stopped.
 *
 * Multibind implementations, for example `multibind<MiskApplicationListener>()`. They are called on the starting and
 * stopping threads, so they should return quickly. Applications that run their services without `MiskApplication` never
 * call them.
 */
interface MiskApplicationListener {
  /** Every service is healthy and the health server, if any, is serving. */
  fun applicationStarted() {}

  /** Every service has stopped and the web and health servers have shut down. */
  fun applicationStopped() {}
}
