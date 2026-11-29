package misk.web.actions

import com.squareup.protos.test.grpc.HelloReply
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.nio.charset.Charset
import misk.MiskTestingServiceModule
import misk.inject.KAbstractModule
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.web.Get
import misk.web.PathParam
import misk.web.Post
import misk.web.RequestBody
import misk.web.RequestContentType
import misk.web.ResponseContentType
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.jetty.JettyService
import misk.web.mediatype.MediaTypes
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
class ResponseContentTypeTest {
  @MiskTestModule val module = TestModule()

  @Inject private lateinit var jettyService: JettyService

  private val httpClient = OkHttpClient()

  @Test
  fun `the Accept header can control what response type is returned if the endpoint supports it`() {
    val requestForJson = get("/hello/jeff", MediaTypes.APPLICATION_JSON_MEDIA_TYPE)
    val jsonResponse = httpClient.newCall(requestForJson).execute()
    assertThat(jsonResponse.code).isEqualTo(200)
    assertThat(jsonResponse.body!!.string()).isEqualTo("""{"message":"howdy, jeff"}""")

    val requestForProto = get("/hello/jeff", MediaTypes.APPLICATION_PROTOBUF_MEDIA_TYPE)
    val protoResponse = httpClient.newCall(requestForProto).execute()
    assertThat(protoResponse.code).isEqualTo(200)
    assertThat(protoResponse.body!!.string())
      .isEqualTo(HelloReply("howdy, jeff").encodeByteString().string(Charset.defaultCharset()))
  }

  @Test
  fun `the Accept header does not allow unsupported types to be returned`() {
    // Make sure if we don't specify an Accept header, that it defaults to only specified response
    // content type, which in this case is JSON.
    val headerlessRequest = get("/hello-json/jeff")
    val headerlessResponse = httpClient.newCall(headerlessRequest).execute()
    assertThat(headerlessResponse.code).isEqualTo(200)
    assertThat(headerlessResponse.body!!.string()).isEqualTo("""{"message":"howdy, jeff"}""")

    val requestForJson = get("/hello-json/jeff", MediaTypes.APPLICATION_JSON_MEDIA_TYPE)
    val jsonResponse = httpClient.newCall(requestForJson).execute()
    assertThat(jsonResponse.code).isEqualTo(200)
    assertThat(jsonResponse.body!!.string()).isEqualTo("""{"message":"howdy, jeff"}""")

    val requestForProto = get("/hello-json/jeff", MediaTypes.APPLICATION_PROTOBUF_MEDIA_TYPE)
    val protoResponse = httpClient.newCall(requestForProto).execute()
    assertThat(protoResponse.code).isEqualTo(415)
  }

  @Test
  fun `if no Accept header is specified the first supported content type is preferred`() {
    // Since we don't specify an Accept header, the first supported content type is used which is
    // JSON for this particular endpoint.
    val headerlessRequest = get("/hello/jeff")
    val headerlessResponse = httpClient.newCall(headerlessRequest).execute()
    assertThat(headerlessResponse.code).isEqualTo(200)
    assertThat(headerlessResponse.body!!.string()).isEqualTo("""{"message":"howdy, jeff"}""")
  }

  @Test
  fun `protobuf endpoint with media type parameters still gets synthetic JSON variant`() {
    val request =
      Request.Builder()
        .post("""{"message":"jeff"}""".toRequestBody(MediaTypes.APPLICATION_JSON_MEDIA_TYPE))
        .url(jettyService.httpServerUrl.newBuilder().encodedPath("/hello-proto-params").build())
        .header("Accept", MediaTypes.APPLICATION_JSON)
        .build()
    val response = httpClient.newCall(request).execute()
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body!!.string()).isEqualTo("""{"message":"howdy, jeff"}""")
  }

  class TestModule : KAbstractModule() {
    override fun configure() {
      install(WebServerTestingModule())
      install(MiskTestingServiceModule())
      install(WebActionModule.create<HelloAction>())
    }
  }

  @Singleton
  class HelloAction @Inject constructor() : WebAction {
    @Get("/hello/{name}")
    @ResponseContentType(MediaTypes.APPLICATION_JSON, MediaTypes.APPLICATION_PROTOBUF)
    fun sayHello(@PathParam("name") name: String): HelloReply {
      return HelloReply.Builder().message("howdy, $name").build()
    }

    @Get("/hello-json/{name}")
    @ResponseContentType(MediaTypes.APPLICATION_JSON)
    fun sayHelloJson(@PathParam("name") name: String): HelloReply {
      return HelloReply.Builder().message("howdy, $name").build()
    }

    @Post("/hello-proto-params")
    @RequestContentType("Application/X-Protobuf; charset=utf-8")
    @ResponseContentType("Application/X-Protobuf; charset=utf-8")
    fun sayHelloProtoParams(@RequestBody request: HelloReply): HelloReply {
      return HelloReply.Builder().message("howdy, ${request.message}").build()
    }
  }

  private fun get(path: String, acceptedMediaType: MediaType? = null): Request {
    return Request.Builder()
      .get()
      .url(jettyService.httpServerUrl.newBuilder().encodedPath(path).build())
      .header("Accept", acceptedMediaType.toString())
      .build()
  }
}
