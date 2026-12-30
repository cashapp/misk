package misk.web.actions

import com.squareup.moshi.Moshi
import jakarta.inject.Inject
import kotlin.reflect.jvm.isAccessible
import misk.MiskTestingServiceModule
import misk.inject.KAbstractModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.BoundAction
import misk.web.Get
import misk.web.Post
import misk.web.Put
import misk.web.RequestBody
import misk.web.RequestContentType
import misk.web.ResponseContentType
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.jetty.JettyService
import misk.web.jetty.WebActionsServlet
import misk.web.mediatype.MediaTypes
import misk.web.mediatype.asMediaType
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@MiskTest(startService = true)
class NotFoundActionTest {
  @MiskTestModule val module = TestModule()

  val httpClient = OkHttpClient()

  data class Packet(val message: String)

  private val jsonMediaType = MediaTypes.APPLICATION_JSON.asMediaType()
  private val plainTextMediaType = MediaTypes.TEXT_PLAIN_UTF8.asMediaType()
  private val weirdMediaType = "application/weird".asMediaType()

  @Inject private lateinit var moshi: Moshi
  @Inject private lateinit var jettyService: JettyService
  @Inject private lateinit var webActionsServlet: WebActionsServlet

  private val packetJsonAdapter
    get() = moshi.adapter(Packet::class.java)

  @Test
  fun postJsonExpectJsonPathNotFound() {
    val requestContent = packetJsonAdapter.toJson(Packet("my friend"))
    val request = post("/unknown", jsonMediaType, requestContent, jsonMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(404)
  }

  @Test
  fun postTextExpectTextPathNotFound() {
    val request = post("/unknown", plainTextMediaType, "my friend", plainTextMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(404)
  }

  @Test
  fun postArbitraryExpectArbitraryPathNotFound() {
    val request = post("/unknown", weirdMediaType, "my friend", weirdMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(404)
  }

  @Test
  fun getJsonPathNotFound() {
    val request = get("/unknown", jsonMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(404)
  }

  @Test
  fun getTextPathNotFound() {
    val request = get("/unknown", plainTextMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(404)
    assertThat(response.body!!.source().readUtf8())
      .isEqualTo(
        """
        |Nothing found at /unknown.
        |
        |Received:
        |GET /unknown
        |Accept: text/plain;charset=utf-8
        |"""
          .trimMargin()
      )
  }

  @Test
  fun getArbitraryPathNotFound() {
    val request = get("/unknown", weirdMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(404)
  }

  @Test
  fun headPathNotFound() {
    val request = head("/unknown", weirdMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(404)
  }

  @Test
  fun responseMessageSuggestsAlternativeMethod() {
    val wrongMethod = get("/echo", plainTextMediaType)
    val response = httpClient.newCall(wrongMethod).execute()
    assertThat(response.code).isEqualTo(405)
    assertThat(response.headers("Allow")).containsExactly("POST")
    assertThat(response.body!!.source().readUtf8())
      .isEqualTo(
        """
        |Nothing found at /echo.
        |
        |Received:
        |GET /echo
        |Accept: text/plain;charset=utf-8
        |
        |Alternative:
        |POST /echo
        |Accept: text/plain;charset=utf-8
        |Content-Type: text/plain;charset=utf-8
        |"""
          .trimMargin()
      )
  }

  @Test
  fun responseMessageSuggestsContentType() {
    val wrongContentType = post("/echo", weirdMediaType, "hello")
    val response = httpClient.newCall(wrongContentType).execute()
    assertThat(response.code).isEqualTo(415)
    assertThat(response.body!!.source().readUtf8())
      .isEqualTo(
        """
        |Nothing found at /echo.
        |
        |Received:
        |POST /echo
        |Accept: */*
        |Content-Type: application/weird; charset=utf-8
        |
        |Alternative:
        |POST /echo
        |Accept: text/plain;charset=utf-8
        |Content-Type: text/plain;charset=utf-8
        |"""
          .trimMargin()
      )
  }

  @Test
  fun responseMessageSuggestsAcceptType() {
    val wrongAccept = post("/echo", plainTextMediaType, "hello", weirdMediaType)
    val response = httpClient.newCall(wrongAccept).execute()
    assertThat(response.code).isEqualTo(406)
    assertThat(response.body!!.source().readUtf8())
      .isEqualTo(
        """
        |Nothing found at /echo.
        |
        |Received:
        |POST /echo
        |Accept: application/weird
        |Content-Type: text/plain;charset=utf-8
        |
        |Alternative:
        |POST /echo
        |Accept: text/plain;charset=utf-8
        |Content-Type: text/plain;charset=utf-8
        |"""
          .trimMargin()
      )
  }

  @Test
  fun wrongContentTypeAndAcceptIsUnsupportedMediaType() {
    val request = post("/echo", weirdMediaType, "hello", weirdMediaType)
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(415)
    assertThat(response.header("Allow")).isNull()
  }

  @ParameterizedTest
  @ValueSource(strings = ["PUT", "PATCH", "DELETE"])
  fun otherMethodsReturnMethodNotAllowed(method: String) {
    val response = httpClient.newCall(request(method, "/echo")).execute()
    assertThat(response.code).isEqualTo(405)
    assertThat(response.headers("Allow")).containsExactly("POST")
  }

  @ParameterizedTest
  @ValueSource(strings = ["PUT", "PATCH", "DELETE"])
  fun otherMethodsPathNotFound(method: String) {
    val response = httpClient.newCall(request(method, "/unknown")).execute()
    assertThat(response.code).isEqualTo(404)
    assertThat(response.header("Allow")).isNull()
  }

  @Test
  fun allowListsEveryMethodOfThePath() {
    val response = httpClient.newCall(request("DELETE", "/item")).execute()
    assertThat(response.code).isEqualTo(405)
    assertThat(response.headers("Allow")).containsExactly("GET, HEAD, PUT")
  }

  @Test
  fun suggestingAlternativesDoesNotBuildActionMetadata() {
    val wrongMethod = get("/echo", plainTextMediaType)
    assertThat(httpClient.newCall(wrongMethod).execute().code).isEqualTo(405)
    val wrongContentType = post("/echo", weirdMediaType, "hello")
    assertThat(httpClient.newCall(wrongContentType).execute().code).isEqualTo(415)

    val echoAction = webActionsServlet.boundActions.single { it.pathPattern.pattern == "/echo" }
    assertThat(echoAction.isMetadataInitialized()).isFalse()
  }

  private fun BoundAction<*>.isMetadataInitialized(): Boolean {
    val metadataProperty = this::metadata.apply { isAccessible = true }
    return (metadataProperty.getDelegate() as Lazy<*>).isInitialized()
  }

  private fun head(path: String, acceptedMediaType: MediaType? = null): Request {
    return Request.Builder()
      .head()
      .url(jettyService.httpServerUrl.newBuilder().encodedPath(path).build())
      .header("Accept", acceptedMediaType.toString())
      .build()
  }

  private fun get(path: String, acceptedMediaType: MediaType? = null): Request {
    return Request.Builder()
      .get()
      .url(jettyService.httpServerUrl.newBuilder().encodedPath(path).build())
      .header("Accept", acceptedMediaType.toString())
      .build()
  }

  private fun request(method: String, path: String): Request {
    return Request.Builder()
      .method(method, "hello".toRequestBody(plainTextMediaType))
      .url(jettyService.httpServerUrl.newBuilder().encodedPath(path).build())
      .build()
  }

  private fun post(
    path: String,
    contentType: MediaType,
    content: String,
    acceptedMediaType: MediaType? = null,
  ): Request {
    return Request.Builder()
      .post(content.toRequestBody(contentType))
      .url(jettyService.httpServerUrl.newBuilder().encodedPath(path).build())
      .apply {
        if (acceptedMediaType != null) {
          header("Accept", acceptedMediaType.toString())
        }
      }
      .build()
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<EchoAction>())
      install(WebActionModule.create<EchoFooAction>())
      install(WebActionModule.create<ItemAction>())
    }
  }

  private class EchoAction @Inject constructor() : WebAction {
    @Post("/echo")
    @RequestContentType(MediaTypes.TEXT_PLAIN_UTF8)
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun echo(@RequestBody body: String): String = body
  }

  // Include another action that shared the same root path, because we want to make sure that it is
  // not accidentally suggested by the NotFoundAction.
  private class EchoFooAction @Inject constructor() : WebAction {
    @Post("/echo/foo")
    @RequestContentType(MediaTypes.TEXT_PLAIN_UTF8)
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun echo(@RequestBody body: String): String = "foo $body"
  }

  private class ItemAction @Inject constructor() : WebAction {
    @Get("/item")
    @Put("/item")
    @RequestContentType(MediaTypes.ALL)
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun item(): String = "item"
  }
}
