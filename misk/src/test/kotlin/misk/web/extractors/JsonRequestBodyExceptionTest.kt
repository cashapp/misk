package misk.web.extractors

import jakarta.inject.Inject
import misk.MiskTestingServiceModule
import misk.inject.KAbstractModule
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
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import java.io.EOFException
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import misk.web.marshal.JsonUnmarshaller
import okhttp3.Headers
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.assertj.core.api.Assertions.assertThatThrownBy

/**
 * Tests that JSON parsing exceptions (invalid structure, malformed syntax, and empty or truncated
 * bodies) are properly mapped to HTTP 400 Bad Request responses, while transport read failures
 * still propagate as [java.io.IOException].
 */
@MiskTest(startService = true)
internal class JsonRequestBodyExceptionTest {

  @MiskTestModule
  val module = TestModule()

  @Inject
  lateinit var jettyService: JettyService

  @Inject
  lateinit var moshi: Moshi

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

  @Test
  fun `empty JSON body returns 400 Bad Request`() {
    val response = postJson("/echo", "")
    assertThat(response.code).isEqualTo(HTTP_BAD_REQUEST)
  }

  @Test
  fun `truncated JSON body returns 400 Bad Request`() {
    val response = postJson("/echo", """{"name":""")
    assertThat(response.code).isEqualTo(HTTP_BAD_REQUEST)
  }

  @Test
  fun `malformed JSON syntax returns 400 Bad Request`() {
    val response = postJson("/echo", "hello")
    assertThat(response.code).isEqualTo(HTTP_BAD_REQUEST)
  }

  @Test
  fun `nullable request body with empty or malformed JSON returns 400 Bad Request`() {
    assertThat(postJson("/nullable", "").code).isEqualTo(HTTP_BAD_REQUEST)
    assertThat(postJson("/nullable", """{"name":""").code).isEqualTo(HTTP_BAD_REQUEST)
    assertThat(postJson("/nullable", "hello").code).isEqualTo(HTTP_BAD_REQUEST)
  }

  @Test
  fun `transport EOFException from underlying source is not converted to BadRequestException`() {
    @Suppress("UNCHECKED_CAST")
    val unmarshaller = JsonUnmarshaller(moshi.adapter(EchoRequest::class.java) as JsonAdapter<Any>)
    val failingSource =
      object : Source {
        override fun read(sink: Buffer, byteCount: Long): Long = throw EOFException("client disconnected")

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
      }.buffer()

    assertThatThrownBy { unmarshaller.unmarshal(Headers.EMPTY, failingSource) }
      .isInstanceOf(EOFException::class.java)
      .hasMessage("client disconnected")
  }

  @Test
  fun `valid JSON returns 200 OK`() {
    val validJson = """{"name": "test", "count": 5}"""
    val response = postJson("/echo", validJson)
    assertThat(response.code).isEqualTo(200)
  }

  private fun postJson(path: String, body: String): okhttp3.Response {
    val httpClient = OkHttpClient()
    val request = Request.Builder()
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

    @Post("/nullable")
    @RequestContentType(MediaTypes.APPLICATION_JSON)
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun nullable(@RequestBody request: EchoRequest?): EchoRequest {
      return request ?: EchoRequest("default", 0)
    }
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<EchoAction>())
    }
  }
}
