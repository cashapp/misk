package misk.web.jetty

import java.io.IOException
import java.net.SocketAddress
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import jnr.unixsocket.UnixSocketChannel
import misk.logging.getLogger
import org.eclipse.jetty.io.EofException
import org.eclipse.jetty.io.ManagedSelector
import org.eclipse.jetty.io.SelectableChannelEndPoint
import org.eclipse.jetty.util.BufferUtil
import org.eclipse.jetty.util.thread.Scheduler

/**
 * A Jetty 12 endpoint backed by a jnr-unixsocket [UnixSocketChannel].
 *
 * Jetty 10's `UnixSocketEndPoint` extended `SocketChannelEndPoint`, but in Jetty 12 that class requires a
 * [java.nio.channels.SocketChannel], which a jnr channel is not. This extends [SelectableChannelEndPoint] instead, with
 * [fill] and [flush] mirroring `SocketChannelEndPoint`.
 */
internal class JnrUnixSocketEndPoint(
  channel: UnixSocketChannel,
  selector: ManagedSelector,
  key: SelectionKey,
  scheduler: Scheduler,
) : SelectableChannelEndPoint(scheduler, channel, selector, key) {
  override fun getChannel(): UnixSocketChannel = super.getChannel() as UnixSocketChannel

  // A unix socket peer is unnamed. Report it as Jetty's JEP-380 connector does, so request.remoteAddr is "", as on
  // Jetty 11. jnr's own address would render as "[family=PF_UNIX path=]".
  override fun getRemoteSocketAddress(): SocketAddress = unnamedPeer

  override fun fill(buffer: ByteBuffer): Int {
    if (isInputShutdown) return -1

    val position = BufferUtil.flipToFill(buffer)
    try {
      val filled = channel.read(buffer)
      if (filled > 0) {
        notIdle()
      } else if (filled == -1) {
        shutdownInput()
      }
      return filled
    } catch (e: IOException) {
      logger.debug(e) { "Unable to read from unix socket" }
      shutdownInput()
      return -1
    } finally {
      BufferUtil.flipToFlush(buffer, position)
    }
  }

  override fun flush(vararg buffers: ByteBuffer): Boolean {
    val flushed =
      try {
        channel.write(buffers)
      } catch (e: IOException) {
        throw EofException(e)
      }
    if (flushed > 0) {
      notIdle()
    }
    return buffers.all { BufferUtil.isEmpty(it) }
  }

  override fun doShutdownOutput() {
    try {
      channel.shutdownOutput()
    } catch (e: IOException) {
      logger.debug(e) { "Unable to shutdown output" }
    }
  }

  companion object {
    private val logger = getLogger<JnrUnixSocketEndPoint>()
    private val unnamedPeer = UnixDomainSocketAddress.of("")
  }
}
