package misk.web.uds

import jakarta.inject.Inject
import jakarta.servlet.http.HttpServletRequest
import java.io.File
import java.util.UUID
import jnr.unixsocket.UnixSocketAddress
import jnr.unixsocket.UnixSocketChannel
import misk.MiskTestingServiceModule
import misk.client.UnixDomainSocketFactory
import misk.inject.KAbstractModule
import misk.scope.ActionScoped
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.Get
import misk.web.HttpCall
import misk.web.ResponseContentType
import misk.web.SocketAddress
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.WebUnixDomainSocketConfig
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

/** Abstract-namespace sockets, named by a leading NUL byte, exist only on Linux. */
@EnabledOnOs(OS.LINUX)
@MiskTest(startService = true)
class AbstractUnixSocketTest {
  @MiskTestModule val module = TestModule()

  @Test
  fun `serves HTTP 1_1 over an abstract socket`() {
    call(Protocol.HTTP_1_1).use { response ->
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_1)
      assertThat(response.body.string()).isEqualTo(socketPath.replace('\u0000', '@'))
    }
  }

  @Test
  fun `serves h2c over an abstract socket`() {
    call(Protocol.H2_PRIOR_KNOWLEDGE).use { response ->
      assertThat(response.protocol).isEqualTo(Protocol.H2_PRIOR_KNOWLEDGE)
      assertThat(response.body.string()).isEqualTo(socketPath.replace('\u0000', '@'))
    }
  }

  /** Jetty 11's connector reported no peer address, so `request.remoteAddr` was empty. */
  @Test
  fun `reports an empty remote address`() {
    call(Protocol.HTTP_1_1, "/remote-addr").use { response -> assertThat(response.body.string()).isEqualTo("[]") }
  }

  /** A non-blocking connect that finds the accept queue full is refused rather than queued. */
  @Test
  fun `queues a burst of non-blocking connects`() {
    val clients = List(40) { UnixSocketChannel.open() }
    try {
      for (client in clients) {
        client.configureBlocking(false)
        assertThat(client.connect(UnixSocketAddress(File(socketPath)))).isTrue()
      }
    } finally {
      clients.forEach { it.close() }
    }
  }

  private fun call(protocol: Protocol, path: String = "/socket"): Response =
    OkHttpClient.Builder()
      .socketFactory(UnixDomainSocketFactory(File(socketPath)))
      .protocols(listOf(protocol))
      .build()
      .newCall(Request.Builder().url("http://localhost$path").build())
      .execute()

  /** Responds with the socket the request arrived on, with NUL shown as '@' since headers and logs can't carry it. */
  class SocketAction @Inject constructor(private val httpCall: ActionScoped<HttpCall>) : WebAction {
    @Get("/socket")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun socket(): String = (httpCall.get().linkLayerLocalAddress as SocketAddress.Unix).path.replace('\u0000', '@')
  }

  class RemoteAddrAction
  @Inject
  constructor(private val request: @JvmSuppressWildcards ActionScoped<HttpServletRequest>) : WebAction {
    @Get("/remote-addr")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun remoteAddr(): String = "[${request.get().remoteAddr}]"
  }

  inner class TestModule : KAbstractModule() {
    override fun configure() {
      install(
        WebServerTestingModule(
          webConfig =
            WebServerTestingModule.TESTING_WEB_CONFIG.copy(
              unix_domain_sockets = listOf(WebUnixDomainSocketConfig(path = socketPath, h2c = true))
            )
        )
      )
      install(MiskTestingServiceModule())
      install(WebActionModule.create<SocketAction>())
      install(WebActionModule.create<RemoteAddrAction>())
    }
  }

  companion object {
    private val socketPath = "\u0000misk-abstract-${UUID.randomUUID()}"
  }
}
