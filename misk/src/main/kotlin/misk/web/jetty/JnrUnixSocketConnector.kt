package misk.web.jetty

import java.io.File
import java.io.IOException
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.spi.SelectorProvider
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import jnr.unixsocket.UnixServerSocketChannel
import jnr.unixsocket.UnixSocketAddress
import jnr.unixsocket.UnixSocketChannel
import misk.logging.getLogger
import org.eclipse.jetty.io.ByteBufferPool
import org.eclipse.jetty.io.Connection
import org.eclipse.jetty.io.EndPoint
import org.eclipse.jetty.io.ManagedSelector
import org.eclipse.jetty.io.SelectorManager
import org.eclipse.jetty.server.AbstractConnector
import org.eclipse.jetty.server.ConnectionFactory
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.util.thread.Scheduler

/**
 * A Jetty 12 connector that listens on a jnr-unixsocket [UnixServerSocketChannel].
 *
 * Jetty 12 removed its jnr-based `UnixSocketConnector`, and the JDK's JEP-380 sockets behind
 * [org.eclipse.jetty.unixdomain.server.UnixDomainServerConnector] cannot bind Linux abstract-namespace sockets (paths
 * with a leading NUL byte). Services whose sidecar still targets an abstract socket need this connector until they move
 * to file-based sockets.
 *
 * This is a port of Jetty 11's `org.eclipse.jetty.unixsocket.server.UnixSocketConnector`. The selector wiring is
 * unchanged; [JnrUnixSocketEndPoint] carries the Jetty 12 adaptation.
 */
class JnrUnixSocketConnector
internal constructor(
  server: Server,
  executor: Executor?,
  scheduler: Scheduler?,
  bufferPool: ByteBufferPool?,
  selectors: Int,
  val unixSocket: String,
  vararg factories: ConnectionFactory,
) : AbstractConnector(server, executor, scheduler, bufferPool, 0, *factories) {
  internal val selectorManager =
    UnixSocketConnectorManager(getExecutor(), getScheduler(), if (selectors > 0) selectors else 1)

  @Volatile private var acceptChannel: UnixServerSocketChannel? = null
  @Volatile private var selectorProvider: SelectorProvider? = null

  private val isAbstract = unixSocket.startsWith('\u0000')

  init {
    addBean(selectorManager, true)
  }

  override fun getTransport(): Any? = acceptChannel

  override fun doStart() {
    open()
    super.doStart()
    // There are no acceptor threads: the selector manager accepts asynchronously.
    selectorManager.acceptor(acceptChannel)
  }

  override fun doStop() {
    super.doStop()
    close()
  }

  /**
   * Closes the listening socket before the graceful wait.
   *
   * [AbstractConnector]'s graceful shutdown only completes once its endpoint set is empty, so the listening socket must
   * stop accepting first. `AbstractNetworkConnector` does this for socket-based connectors, but this connector extends
   * [AbstractConnector] directly. Without it, `Server.doStop` waits for the whole stop timeout and throws.
   *
   * This must not throw: `Graceful.shutdown` invokes every participant in one stream, so a throw here would skip the
   * graceful wait for all of them.
   */
  override fun shutdown(): CompletableFuture<Void> {
    try {
      close()
    } catch (e: Exception) {
      logger.warn(e) { "Failed to close unix socket ${displayName()} during graceful shutdown" }
    }
    return super.shutdown()
  }

  private fun open() {
    if (acceptChannel != null) return

    // jnr binds a path with a leading NUL byte in the Linux abstract namespace.
    val serverChannel = UnixServerSocketChannel.open()
    try {
      serverChannel.configureBlocking(false)
      serverChannel.socket().bind(UnixSocketAddress(File(unixSocket)), ACCEPT_QUEUE_SIZE)
    } catch (e: IOException) {
      serverChannel.close()
      throw IOException("Failed to bind unix socket ${displayName()}", e)
    }
    addBean(serverChannel)
    selectorProvider = serverChannel.provider()
    acceptChannel = serverChannel
  }

  private fun close() {
    val serverChannel = acceptChannel ?: return
    acceptChannel = null
    removeBean(serverChannel)
    try {
      serverChannel.close()
    } catch (e: IOException) {
      logger.warn(e) { "Unable to close unix socket ${displayName()}" }
    }
    if (!isAbstract) {
      try {
        Files.deleteIfExists(Path.of(unixSocket))
      } catch (e: IOException) {
        logger.warn(e) { "Unable to delete unix socket $unixSocket" }
      }
    }
  }

  override fun accept(acceptorID: Int) {
    throw UnsupportedOperationException("JnrUnixSocketConnector accepts through its selector manager")
  }

  /**
   * Must be called only after the endpoint has been added to [AbstractConnector]'s endpoint set.
   * `AbstractConnector.shutdown()` sets its shutdown flag and then re-times that set in a single pass, so an endpoint
   * added after that pass would otherwise hold the graceful wait open for its full idle timeout.
   */
  private fun applyShutdownIdleTimeout(endPoint: EndPoint) {
    if (isShutdown && shutdownIdleTimeout >= 0) {
      endPoint.idleTimeout = shutdownIdleTimeout
    }
  }

  private fun displayName() = unixSocket.replace('\u0000', '@')

  internal inner class UnixSocketConnectorManager(executor: Executor, scheduler: Scheduler, selectors: Int) :
    SelectorManager(executor, scheduler, selectors) {

    public override fun newSelector(): Selector {
      // jnr channels cannot register with a java.nio selector, so open one from jnr's provider. Read the cached
      // provider rather than the accept channel: a failed selector can be replaced during the graceful drain, after
      // shutdown() has closed the listening socket.
      val provider = selectorProvider ?: throw IOException("unix socket ${displayName()} has never been opened")
      return provider.openSelector()
    }

    override fun accepted(channel: SelectableChannel) {
      channel.configureBlocking(false)
      accept(channel)
    }

    override fun doAccept(server: SelectableChannel): SelectableChannel? = (server as UnixServerSocketChannel).accept()

    override fun newEndPoint(
      channel: SelectableChannel,
      selector: ManagedSelector,
      selectionKey: SelectionKey,
    ): EndPoint {
      val endPoint = JnrUnixSocketEndPoint(channel as UnixSocketChannel, selector, selectionKey, getScheduler())
      endPoint.idleTimeout = this@JnrUnixSocketConnector.idleTimeout
      return endPoint
    }

    override fun newConnection(channel: SelectableChannel, endpoint: EndPoint, attachment: Any?): Connection =
      defaultConnectionFactory.newConnection(this@JnrUnixSocketConnector, endpoint)

    public override fun endPointOpened(endpoint: EndPoint) {
      super.endPointOpened(endpoint)
      onEndPointOpened(endpoint)
      applyShutdownIdleTimeout(endpoint)
    }

    public override fun endPointClosed(endpoint: EndPoint) {
      onEndPointClosed(endpoint)
      super.endPointClosed(endpoint)
    }
  }

  companion object {
    private val logger = getLogger<JnrUnixSocketConnector>()

    /**
     * jnr passes the backlog straight to listen(2), so 0 queues about one pending connection and refuses the rest of a
     * burst of non-blocking connects, such as Envoy's. 50 is the backlog the JDK gives
     * [org.eclipse.jetty.unixdomain.server.UnixDomainServerConnector] for file sockets.
     */
    private const val ACCEPT_QUEUE_SIZE = 50
  }
}
