package misk.web.marshal

import jakarta.inject.Inject
import misk.MiskTestingServiceModule
import misk.inject.KAbstractModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.Get
import misk.web.Response
import misk.web.ResponseContentType
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.WebTestClient
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes
import misk.web.toResponseBody
import okhttp3.Headers.Companion.headersOf
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class PlainTextResponseTest {
  @MiskTestModule val module = TestModule()

  @Inject private lateinit var webTestClient: WebTestClient

  @Test
  fun returnAsObject() {
    assertThat(get("/response/as-object")).isEqualTo("as-object")
  }

  @Test
  fun returnAsString() {
    assertThat(get("/response/as-string")).isEqualTo("as-string")
  }

  @Test
  fun returnAsByteString() {
    assertThat(get("/response/as-byte-string")).isEqualTo("as-byte-string")
  }

  @Test
  fun returnAsResponseBody() {
    assertThat(get("/response/as-response-body")).isEqualTo("as-response-body")
  }

  @Test
  fun returnAsObjectResponse() {
    assertThat(get("/response/as-wrapped-object")).isEqualTo("as-object")
  }

  @Test
  fun returnAsStringResponse() {
    assertThat(get("/response/as-wrapped-string")).isEqualTo("as-string")
  }

  @Test
  fun returnAsByteStringResponse() {
    assertThat(get("/response/as-wrapped-byte-string")).isEqualTo("as-byte-string")
  }

  @Test
  fun returnAsResponseBodyResponse() {
    assertThat(get("/response/as-wrapped-response-body")).isEqualTo("as-response-body")
  }

  @Test
  fun returnAsStringWithDeclaredCharset() {
    val response = webTestClient.get("/response/as-latin1-string").response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.header("Content-Type")).isEqualTo("text/plain;charset=iso-8859-1")
    assertThat(response.body.bytes()).isEqualTo(byteArrayOf(0xe9.toByte()))
  }

  @Test
  fun returnAsStringResponseWithDynamicCharsetHeader() {
    val response = webTestClient.get("/response/as-dynamic-latin1-string").response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.header("Content-Type")).isEqualTo("text/plain;charset=iso-8859-1")
    assertThat(response.body.bytes()).isEqualTo(byteArrayOf(0xe9.toByte()))
  }

  @Test
  fun returnAsStringWithUnknownCharsetFallsBackToUtf8() {
    val response = webTestClient.get("/response/as-unknown-charset-string").response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.bytes()).isEqualTo("é".toByteArray(Charsets.UTF_8))
  }

  class ReturnAsObject @Inject constructor() : WebAction {
    @Get("/response/as-object")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call() = MessageWrapper("as-object")
  }

  class ReturnAsString @Inject constructor() : WebAction {
    @Get("/response/as-string") @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8) fun call() = "as-string"
  }

  class ReturnAsByteString @Inject constructor() : WebAction {
    @Get("/response/as-byte-string")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call(): ByteString = "as-byte-string".encodeUtf8()
  }

  class ReturnAsResponseBody @Inject constructor() : WebAction {
    @Get("/response/as-response-body")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call() = "as-response-body".toResponseBody()
  }

  class ReturnAsObjectResponse @Inject constructor() : WebAction {
    @Get("/response/as-wrapped-object")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call(): Response<MessageWrapper> = Response(MessageWrapper("as-object"))
  }

  class ReturnAsStringResponse @Inject constructor() : WebAction {
    @Get("/response/as-wrapped-string")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call() = Response("as-string")
  }

  class ReturnAsByteStringResponse @Inject constructor() : WebAction {
    @Get("/response/as-wrapped-byte-string")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call() = Response("as-byte-string".encodeUtf8())
  }

  class ReturnAsResponseBodyResponse @Inject constructor() : WebAction {
    @Get("/response/as-wrapped-response-body")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call() = Response("as-response-body".encodeUtf8())
  }

  class ReturnAsLatin1String @Inject constructor() : WebAction {
    @Get("/response/as-latin1-string")
    @ResponseContentType("text/plain;charset=iso-8859-1")
    fun call(): String = "é"
  }

  class ReturnAsDynamicLatin1String @Inject constructor() : WebAction {
    @Get("/response/as-dynamic-latin1-string")
    fun call(): Response<String> =
      Response(body = "é", headers = headersOf("Content-Type", "text/plain;charset=iso-8859-1"))
  }

  class ReturnAsUnknownCharsetString @Inject constructor() : WebAction {
    @Get("/response/as-unknown-charset-string")
    @ResponseContentType("text/plain;charset=invalid-charset")
    fun call(): String = "é"
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<ReturnAsObject>())
      install(WebActionModule.create<ReturnAsString>())
      install(WebActionModule.create<ReturnAsByteString>())
      install(WebActionModule.create<ReturnAsResponseBody>())
      install(WebActionModule.create<ReturnAsObjectResponse>())
      install(WebActionModule.create<ReturnAsStringResponse>())
      install(WebActionModule.create<ReturnAsByteStringResponse>())
      install(WebActionModule.create<ReturnAsResponseBodyResponse>())
      install(WebActionModule.create<ReturnAsLatin1String>())
      install(WebActionModule.create<ReturnAsDynamicLatin1String>())
      install(WebActionModule.create<ReturnAsUnknownCharsetString>())
    }
  }

  fun get(path: String): String =
    webTestClient
      .get(path)
      .apply {
        assertThat(response.code).isEqualTo(200)
        assertThat(response.header("Content-Type")).isEqualTo(MediaTypes.TEXT_PLAIN_UTF8)
      }
      .response
      .body!!
      .string()

  class MessageWrapper(private val message: String) {
    override fun toString() = message
  }
}
