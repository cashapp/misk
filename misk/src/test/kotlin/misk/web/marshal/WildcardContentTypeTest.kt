package misk.web.marshal

import jakarta.inject.Inject
import misk.MiskTestingServiceModule
import misk.inject.KAbstractModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.Get
import misk.web.ResponseContentType
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.WebTestClient
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class WildcardContentTypeTest {
  @MiskTestModule val module = TestModule()

  @Inject private lateinit var webTestClient: WebTestClient

  @Test
  fun `wildcard response content type is omitted`() {
    val response = webTestClient.get("/all").response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.header("Content-Type")).isNull()
    assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff")
    assertThat(response.body!!.string()).isEqualTo("all")
  }

  @Test
  fun `unannotated string response omits content type and sets nosniff`() {
    val response = webTestClient.get("/string").response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.header("Content-Type")).isNull()
    assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff")
    assertThat(response.body!!.string()).isEqualTo("<b>hello</b>")
  }

  @Test
  fun `declared content type is preserved`() {
    val response = webTestClient.get("/json").response
    assertThat(response.code).isEqualTo(200)
    assertThat(response.header("Content-Type")).isEqualTo(MediaTypes.APPLICATION_JSON)
    assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff")
    assertThat(response.body!!.string()).isEqualTo("""{"ok":true}""")
  }

  class AllAction @Inject constructor() : WebAction {
    @Get("/all")
    @ResponseContentType(MediaTypes.ALL)
    fun call(): String = "all"
  }

  class StringAction @Inject constructor() : WebAction {
    @Get("/string")
    fun call(): String = "<b>hello</b>"
  }

  class JsonAction @Inject constructor() : WebAction {
    @Get("/json")
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun call(): String = """{"ok":true}"""
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<AllAction>())
      install(WebActionModule.create<StringAction>())
      install(WebActionModule.create<JsonAction>())
    }
  }
}
