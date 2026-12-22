package misk.web.jetty

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import jnr.unixsocket.UnixServerSocketChannel
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.jetty.io.ByteArrayEndPoint
import org.eclipse.jetty.server.HttpConnectionFactory
import org.eclipse.jetty.server.Server
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class JnrUnixSocketConnectorTest {
  // Under /tmp rather than the default temp dir: unix socket paths are capped near 104 bytes on macOS.
  private val socketDir = Files.createTempDirectory(Path.of("/tmp"), "jnr")
  private val socketPath = socketDir.resolve("test.sock")
  private val server = Server()

  @AfterEach
  fun tearDown() {
    server.stop()
    socketDir.toFile().deleteRecursively()
  }

  /**
   * [org.eclipse.jetty.server.AbstractConnector]'s graceful shutdown completes only once its endpoint set is empty, so
   * the listening socket must stop accepting before the wait begins.
   */
  @Test
  fun `shutdown closes the listening socket before the graceful wait`() {
    val connector = startConnector()
    val acceptChannel = connector.transport as UnixServerSocketChannel

    val drained = connector.shutdown()

    assertThat(acceptChannel.isOpen).isFalse()
    assertThat(connector.transport).isNull()
    drained.get(10, TimeUnit.SECONDS)
  }

  /**
   * `AbstractConnector.shutdown()` re-times its endpoint set in a single pass, and `ManagedSelector` adds an endpoint
   * to that set only after building its connection. An endpoint that arrives in between would otherwise hold the
   * graceful wait open for its full idle timeout.
   */
  @Test
  fun `endpoint opened after shutdown gets the shutdown idle timeout`() {
    val connector = startConnector()
    val manager = connector.selectorManager
    // Present during shutdown's pass, so the graceful wait stays pending until the late endpoint closes.
    val incumbent = ByteArrayEndPoint().apply { idleTimeout = connector.idleTimeout }
    manager.endPointOpened(incumbent)
    val late = ByteArrayEndPoint().apply { idleTimeout = connector.idleTimeout }

    val drained = connector.shutdown()
    manager.endPointOpened(late)

    assertThat(drained.isDone).isFalse()
    assertThat(late.idleTimeout).isEqualTo(connector.shutdownIdleTimeout)

    manager.endPointClosed(late)
    manager.endPointClosed(incumbent)
    drained.get(10, TimeUnit.SECONDS)
  }

  /** A negative shutdown idle timeout is Jetty's opt-out from re-timing endpoints. */
  @Test
  fun `negative shutdown idle timeout leaves a late endpoint alone`() {
    val connector = startConnector()
    connector.shutdownIdleTimeout = -1
    val late = ByteArrayEndPoint().apply { idleTimeout = connector.idleTimeout }

    connector.shutdown()
    connector.selectorManager.endPointOpened(late)

    assertThat(late.idleTimeout).isEqualTo(connector.idleTimeout)
    connector.selectorManager.endPointClosed(late)
  }

  /**
   * `ManagedSelector` replaces a failed selector at any point while the manager runs, including the graceful drain
   * after shutdown has closed the listening socket.
   */
  @Test
  fun `selector can be replaced after shutdown closes the listening socket`() {
    val connector = startConnector()

    connector.shutdown()

    connector.selectorManager.newSelector().use { assertThat(it.isOpen).isTrue() }
  }

  @Test
  fun `stop deletes the socket file`() {
    startConnector()
    assertThat(socketPath).exists()

    server.stop()

    assertThat(socketPath).doesNotExist()
  }

  private fun startConnector(): JnrUnixSocketConnector {
    val connector = JnrUnixSocketConnector(server, null, null, null, 1, socketPath.toString(), HttpConnectionFactory())
    connector.idleTimeout = 30_000
    server.addConnector(connector)
    // Teardown must not wait on the endpoints these tests leave open.
    server.stopTimeout = 0
    server.start()
    return connector
  }
}
