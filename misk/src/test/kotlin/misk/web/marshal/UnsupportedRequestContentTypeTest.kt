package misk.web.marshal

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
import misk.web.mediatype.asMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody as OkHttpRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class UnsupportedRequestContentTypeTest {
  data class Packet(val message: String)

  @MiskTestModule val module = TestModule()

  @Inject lateinit var jettyService: JettyService

  private val httpClient = OkHttpClient()

  @Test
  fun `unparseable content type on a json action is 415`() {
    val response = post("/json", "".toRequestBody(null), "garbage")

    assertThat(response.code).isEqualTo(415)
    assertThat(response.body?.string()).contains("Content-Type: garbage")
  }

  @Test
  fun `text csv on an untyped action is 415`() {
    val response = post("/untyped", "".toRequestBody("text/csv".asMediaType()))

    assertThat(response.code).isEqualTo(415)
    assertThat(response.body?.string()).contains("unsupported Content-Type: text/csv")
  }

  @Test
  fun `vendor json on an untyped action is 415`() {
    val response = post("/untyped", "".toRequestBody("application/vnd.api+json".asMediaType()))

    assertThat(response.code).isEqualTo(415)
    assertThat(response.body?.string()).contains("unsupported Content-Type: application/vnd.api+json")
  }

  @Test
  fun `text csv on a json action is 415`() {
    val response = post("/json", "".toRequestBody("text/csv".asMediaType()))

    assertThat(response.code).isEqualTo(415)
    assertThat(response.body?.string()).doesNotContain("internal server error")
  }

  @Test
  fun `missing content type on a json action stays 400`() {
    val response = post("/json", "".toRequestBody(null))

    assertThat(response.code).isEqualTo(400)
    assertThat(response.body?.string()).isEqualTo("Can't parse request: missing Content-Type header")
  }

  @Test
  fun `unparseable content type does not skip a declared media type for a string body`() {
    val response = post("/json-string", "not-json".toRequestBody(null), "garbage")

    assertThat(response.code).isEqualTo(415)
    assertThat(response.body?.string()).contains("Content-Type: garbage")
  }

  @Test
  fun `json action accepts json`() {
    val response = post("/json", """{"message":"hi"}""".toRequestBody(MediaTypes.APPLICATION_JSON.asMediaType()))

    assertThat(response.code).isEqualTo(200)
    assertThat(response.body?.string()).contains("hi")
  }

  private fun post(path: String, body: OkHttpRequestBody, contentType: String? = null): Response {
    val builder =
      Request.Builder().post(body).url(jettyService.httpServerUrl.newBuilder().encodedPath(path).build())
    if (contentType != null) {
      builder.header("Content-Type", contentType)
    }
    return httpClient.newCall(builder.build()).execute()
  }

  class JsonAction @Inject constructor() : WebAction {
    @Post("/json")
    @RequestContentType(MediaTypes.APPLICATION_JSON)
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun call(@RequestBody packet: Packet): Packet = packet
  }

  class UntypedAction @Inject constructor() : WebAction {
    @Post("/untyped")
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun call(@RequestBody packet: Packet): Packet = packet
  }

  class JsonStringAction @Inject constructor() : WebAction {
    @Post("/json-string")
    @RequestContentType(MediaTypes.APPLICATION_JSON)
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call(@RequestBody body: String): String = body
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<JsonAction>())
      install(WebActionModule.create<UntypedAction>())
      install(WebActionModule.create<JsonStringAction>())
    }
  }
}
