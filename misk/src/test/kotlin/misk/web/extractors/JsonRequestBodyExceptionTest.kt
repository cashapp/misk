package misk.web.extractors

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.protos.test.parsing.RequiredFieldMessage
import jakarta.inject.Inject
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.Socket
import misk.MiskTestingServiceModule
import misk.inject.KAbstractModule
import misk.moshi.MoshiAdapterModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.Post
import misk.web.RequestBody
import misk.web.RequestContentType
import misk.web.ResponseContentType
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.actions.WebAction
import misk.web.jetty.JettyService
import misk.web.mediatype.MediaTypes
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Tests that JSON request bodies the server can't use are mapped to HTTP 400 Bad Request responses, and that failures
 * the client's JSON didn't cause are not.
 */
@MiskTest(startService = true)
internal class JsonRequestBodyExceptionTest {

  @MiskTestModule val module = TestModule()

  @Inject lateinit var jettyService: JettyService

  private fun serverUrlBuilder(): HttpUrl.Builder {
    return jettyService.httpServerUrl.newBuilder()
  }

  @Test
  fun `invalid JSON structure returns 400 Bad Request`() {
    // Send JSON with wrong type: item_list expects objects but we send strings
    val invalidJson = """{"name": "test", "count": "not-a-number"}"""
    val response = postJson("/echo", invalidJson)
    assertThat(response.code).isEqualTo(HTTP_BAD_REQUEST)
  }

  @ParameterizedTest
  @ValueSource(strings = ["", """{"name":""", "hello"])
  fun `empty, truncated, or malformed JSON returns 400 Bad Request`(body: String) {
    val response = postJson("/echo", body)
    assertThat(response.code).isEqualTo(HTTP_BAD_REQUEST)
    assertThat(response.body.string()).isEqualTo("Can't parse request")
  }

  @Test
  fun `client that stops sending partway through the JSON gets 499`() {
    val url = jettyService.httpServerUrl
    val statusLine =
      Socket(url.host, url.port).use { socket ->
        val request =
          """
          |POST /echo HTTP/1.1
          |Host: ${url.host}
          |Content-Type: application/json
          |Content-Length: 100
          |
          |{"name":
          """
            .trimMargin()
            .replace("\n", "\r\n")
        socket.getOutputStream().write(request.toByteArray())
        socket.shutdownOutput()
        socket.getInputStream().bufferedReader().readLine()
      }
    assertThat(statusLine).startsWith("HTTP/1.1 499")
  }

  @Test
  fun `null JSON for a non-null request body returns 400 Bad Request`() {
    val response = postJson("/echo", "null")
    assertThat(response.code).isEqualTo(HTTP_BAD_REQUEST)
    assertThat(response.body.string()).isEqualTo("Can't parse request: body must not be null")
  }

  @Test
  fun `null JSON for a nullable request body returns 200 OK`() {
    val response = postJson("/echo-nullable", "null")
    assertThat(response.code).isEqualTo(200)
  }

  @Test
  fun `JSON missing a required proto field returns 400 Bad Request`() {
    val response = postJson("/echo-proto", "{}")
    assertThat(response.code).isEqualTo(HTTP_BAD_REQUEST)
    assertThat(response.body.string()).isEqualTo("Can't parse request")
  }

  @Test
  fun `IllegalStateException from a broken JSON adapter returns 500`() {
    val response = postJson("/broken-adapter", "{}")
    assertThat(response.code).isEqualTo(HTTP_INTERNAL_ERROR)
  }

  @Test
  fun `valid JSON returns 200 OK`() {
    val validJson = """{"name": "test", "count": 5}"""
    val response = postJson("/echo", validJson)
    assertThat(response.code).isEqualTo(200)
  }

  private fun postJson(path: String, body: String): okhttp3.Response {
    val httpClient = OkHttpClient()
    val request =
      Request.Builder()
        .post(body.toRequestBody("application/json".toMediaType()))
        .url(serverUrlBuilder().encodedPath(path).build())
        .build()
    return httpClient.newCall(request).execute()
  }

  data class EchoRequest(val name: String, val count: Int)

  class EchoAction @Inject constructor() : WebAction {
    @Post("/echo")
    @RequestContentType(MediaTypes.APPLICATION_JSON)
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun echo(@RequestBody request: EchoRequest): EchoRequest {
      return request
    }
  }

  class EchoNullableAction @Inject constructor() : WebAction {
    @Post("/echo-nullable")
    @RequestContentType(MediaTypes.APPLICATION_JSON)
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun echo(@RequestBody request: EchoRequest?): EchoRequest {
      return request ?: EchoRequest("default", 0)
    }
  }

  class EchoProtoAction @Inject constructor() : WebAction {
    @Post("/echo-proto")
    @RequestContentType(MediaTypes.APPLICATION_JSON)
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun echo(@RequestBody request: RequiredFieldMessage): RequiredFieldMessage {
      return request
    }
  }

  data class BrokenAdapterRequest(val name: String)

  object BrokenAdapter : JsonAdapter<BrokenAdapterRequest>() {
    override fun fromJson(reader: JsonReader): BrokenAdapterRequest = throw IllegalStateException("broken adapter")

    override fun toJson(writer: JsonWriter, value: BrokenAdapterRequest?) = throw UnsupportedOperationException()
  }

  class BrokenAdapterAction @Inject constructor() : WebAction {
    @Post("/broken-adapter")
    @RequestContentType(MediaTypes.APPLICATION_JSON)
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun echo(@RequestBody request: BrokenAdapterRequest): String {
      return request.name
    }
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<EchoAction>())
      install(WebActionModule.create<EchoNullableAction>())
      install(WebActionModule.create<EchoProtoAction>())
      install(WebActionModule.create<BrokenAdapterAction>())
      install(MoshiAdapterModule<BrokenAdapterRequest>(BrokenAdapter))
    }
  }
}
