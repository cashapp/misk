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
import misk.web.WebTestClient
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class PlainTextRequestTest {
  @MiskTestModule val module = TestModule()

  @Inject private lateinit var webTestClient: WebTestClient

  @Test
  fun passAsString() {
    assertThat(post("/as-string", "foo")).isEqualTo("foo as-string")
  }

  @Test
  fun passAsByteString() {
    assertThat(post("/as-byte-string", "foo")).isEqualTo("foo as-byte-string")
  }

  @Test
  fun passAsStringWithDeclaredCharset() {
    val response = webTestClient.post("/as-text-string", "é", "text/plain;charset=iso-8859-1".toMediaType()).response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("é as-text-string")
  }

  @Test
  fun passAsStringWithUnknownCharsetFallsBackToUtf8() {
    val response =
      webTestClient
        .call("/as-text-string") {
          post("é".toByteArray(Charsets.UTF_8).toRequestBody("text/plain;charset=invalid-charset".toMediaType()))
        }
        .response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("é as-text-string")
  }

  class PassAsString @Inject constructor() : WebAction {
    @Post("/as-string")
    @RequestContentType(MediaTypes.TEXT_PLAIN_UTF8)
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call(@RequestBody message: String): String = "$message as-string"
  }

  class PassAsAnyTextString @Inject constructor() : WebAction {
    @Post("/as-text-string")
    @RequestContentType("text/plain")
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call(@RequestBody message: String): String = "$message as-text-string"
  }

  class PassAsByteString @Inject constructor() : WebAction {
    @Post("/as-byte-string")
    @RequestContentType(MediaTypes.TEXT_PLAIN_UTF8)
    @ResponseContentType(MediaTypes.TEXT_PLAIN_UTF8)
    fun call(@RequestBody messageBytes: ByteString): String = "${messageBytes.utf8()} as-byte-string"
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<PassAsString>())
      install(WebActionModule.create<PassAsAnyTextString>())
      install(WebActionModule.create<PassAsByteString>())
    }
  }

  private fun post(path: String, message: String): String =
    webTestClient
      .post(path, message, MediaTypes.TEXT_PLAIN_UTF8_MEDIA_TYPE)
      .apply {
        assertThat(response.code).isEqualTo(200)
        assertThat(response.header("Content-Type")).isEqualTo(MediaTypes.TEXT_PLAIN_UTF8)
      }
      .response
      .body
      ?.string()!!
}
