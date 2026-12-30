package misk.web.jetty

import java.net.HttpURLConnection
import java.util.ArrayDeque
import misk.web.BoundAction
import misk.web.DispatchMechanism
import misk.web.ServletHttpCall
import misk.web.actions.WebAction
import misk.web.actions.WebSocket
import misk.web.actions.WebSocketListener
import misk.web.http.HttpVersion
import okhttp3.Headers
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.utf8Size
import org.eclipse.jetty.ee9.websocket.api.Session
import org.eclipse.jetty.ee9.websocket.api.WebSocketAdapter
import org.eclipse.jetty.ee9.websocket.api.WriteCallback
import org.eclipse.jetty.ee9.websocket.server.JettyServerUpgradeRequest
import org.eclipse.jetty.ee9.websocket.server.JettyServerUpgradeResponse
import org.eclipse.jetty.ee9.websocket.server.JettyWebSocketCreator

private const val MAX_QUEUE_SIZE = 16 * 1024 * 1024

internal class JettyWebSocket(val request: JettyServerUpgradeRequest, val response: JettyServerUpgradeResponse) :
  WebSocket {

  internal sealed interface Message {
    val byteCount: Long

    data class Text(val text: String) : Message {
      override val byteCount = text.utf8Size()
    }

    data class Binary(val data: ByteString) : Message {
      override val byteCount = data.size.toLong()
    }
  }

  /** Total size of messages enqueued and not yet transmitted by Jetty. */
  private var outgoingQueueSize = 0L

  /** Messages to send when the Web Socket connects. */
  private var queue = ArrayDeque<Message>()

  /** Application's listener to notify of incoming messages from the client. */
  private var listener: WebSocketListener? = null

  private val adapter =
    object : WebSocketAdapter() {
      override fun onWebSocketConnect(sess: Session) {
        super.onWebSocketConnect(sess)
        sendQueue()
      }

      override fun onWebSocketClose(statusCode: Int, reason: String?) {
        super.onWebSocketClose(statusCode, reason)
        listener!!.onClosed(this@JettyWebSocket, statusCode, reason)
      }

      override fun onWebSocketError(cause: Throwable?) {
        listener!!.onFailure(this@JettyWebSocket, cause!!)
      }

      override fun onWebSocketText(message: String?) {
        listener!!.onMessage(this@JettyWebSocket, message!!)
      }

      override fun onWebSocketBinary(payload: ByteArray?, offset: Int, len: Int) {
        listener!!.onMessage(this@JettyWebSocket, payload!!.toByteString(offset, len))
      }
    }

  internal fun upstreamResponse() =
    object : ServletHttpCall.UpstreamResponse {
      override var statusCode: Int
        get() = response.statusCode
        set(value) {
          response.statusCode = value
        }

      override val httpVersion: HttpVersion
        get() = error("No http version for websocket responses")

      override val headers: Headers
        get() = response.headers()

      override fun setHeader(name: String, value: String) {
        response.setHeader(name, value)
      }

      override fun addHeaders(headers: Headers) {
        for (i in 0 until headers.size) {
          response.addHeader(headers.name(i), headers.value(i))
        }
      }

      override fun requireTrailers() = error("no trailers for web sockets")

      override fun setTrailer(name: String, value: String) = error("no trailers for web sockets")

      override fun initWebSocketListener(webSocketListener: WebSocketListener) {
        check(this@JettyWebSocket.listener == null) { "web socket listener already set" }
        this@JettyWebSocket.listener = webSocketListener
      }
    }

  override fun queueSize(): Long {
    return outgoingQueueSize
  }

  override fun send(text: String): Boolean {
    return enqueue(Message.Text(text))
  }

  override fun send(bytes: ByteString): Boolean {
    return enqueue(Message.Binary(bytes))
  }

  private fun enqueue(message: Message): Boolean {
    val byteCount = message.byteCount
    if (outgoingQueueSize + byteCount > MAX_QUEUE_SIZE) {
      close(1001, null)
      return false
    }

    outgoingQueueSize += byteCount
    queue.add(message)
    sendQueue()

    return true
  }

  private fun sendQueue() {
    while (adapter.isConnected && queue.isNotEmpty()) {
      val message = queue.pop()
      val byteCount = message.byteCount
      val callback =
        object : WriteCallback {
          override fun writeSuccess() {
            outgoingQueueSize -= byteCount
          }

          override fun writeFailed(x: Throwable?) {
            outgoingQueueSize -= byteCount
          }
        }
      when (message) {
        is Message.Text -> adapter.remote.sendString(message.text, callback)
        is Message.Binary -> adapter.remote.sendBytes(message.data.asByteBuffer(), callback)
      }
    }
  }

  override fun close(code: Int, reason: String?): Boolean {
    if (adapter.isConnected) {
      adapter.session.close(code, reason)
      return true
    }
    return false
  }

  override fun cancel() {
    adapter.session.disconnect()
  }

  override fun toString(): String {
    val re = request.httpServletRequest
    return "JettyWebSocket[${re.remoteAddr}:${re.remotePort} to ${re.requestURI}]"
  }

  internal class Creator(private val boundActions: Set<BoundAction<out WebAction>>) : JettyWebSocketCreator {
    override fun createWebSocket(
      request: JettyServerUpgradeRequest,
      response: JettyServerUpgradeResponse,
    ): WebSocketAdapter? {
      val realWebSocket = JettyWebSocket(request, response)

      val httpCall =
        ServletHttpCall.create(
          request = request.httpServletRequest,
          dispatchMechanism = DispatchMechanism.WEBSOCKET,
          upstreamResponse = realWebSocket.upstreamResponse(),
          webSocket = realWebSocket,
        )

      val candidateActions =
        boundActions.mapNotNull { it.match(DispatchMechanism.WEBSOCKET, null, listOf(), httpCall.url) }

      val bestAction = candidateActions.sorted().firstOrNull()
      if (bestAction == null) {
        // Jetty 11 answered a declined upgrade with a 503. Jetty 12 sends the current status, which defaults to 200.
        response.statusCode = HttpURLConnection.HTTP_UNAVAILABLE
        return null
      }
      bestAction.action.scopeAndHandle(request.httpServletRequest, httpCall, bestAction.pathMatcher)

      // Jetty 12 upgrades whenever we return a web socket, whatever the status. Jetty 11 only upgraded a 200. Decline
      // rejected calls, such as a 401 from access control, so clients get the error instead of an open connection.
      if (response.statusCode != HttpURLConnection.HTTP_OK) return null
      return realWebSocket.adapter
    }
  }
}
