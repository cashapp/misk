package misk

/**
 * Notified by `MiskApplication` at the edges of its whole lifecycle, which extends past the
 * [com.google.common.util.concurrent.ServiceManager]: the health server starts after every service is healthy, and on
 * shutdown the web and health servers stop after every service has stopped.
 *
 * Multibind implementations, for example `multibind<MiskApplicationListener>()`. They are called on the starting thread
 * and on the thread running the application's shutdown, often a JVM shutdown hook, so they should return quickly and
 * must not call `System.exit` or register shutdown hooks. A listener that throws is logged and doesn't affect the
 * application or the other listeners. Applications that run their services without `MiskApplication` never call them.
 */
interface MiskApplicationListener {
  /** Every service is healthy and the health server, if any, is serving. */
  fun applicationStarted() {}

  /** Every service has stopped and the web and health servers have shut down. */
  fun applicationStopped() {}
}
