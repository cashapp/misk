package misk.web.marshal

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.io.IOException
import kotlin.reflect.KType
import kotlin.reflect.jvm.javaType
import misk.exceptions.BadRequestException
import misk.web.ResponseBody
import misk.web.marshal.Marshaller.Companion.actualResponseType
import misk.web.mediatype.MediaTypes
import okhttp3.Headers
import okhttp3.MediaType
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource

class JsonMarshaller<T>(val adapter: JsonAdapter<T>) : Marshaller<T> {
  override fun contentType() = MediaTypes.APPLICATION_JSON_MEDIA_TYPE

  override fun responseBody(o: T) =
    object : ResponseBody {
      override fun writeTo(sink: BufferedSink) {
        adapter.toJson(sink, o)
      }
    }

  @Singleton
  class Factory @Inject internal constructor(val moshi: Moshi) : Marshaller.Factory {
    override fun create(mediaType: MediaType, type: KType): Marshaller<Any>? {
      if (
        mediaType.type != MediaTypes.APPLICATION_JSON_MEDIA_TYPE.type ||
          mediaType.subtype != MediaTypes.APPLICATION_JSON_MEDIA_TYPE.subtype
      ) {
        return null
      }

      val responseType = actualResponseType(type)
      if (GenericMarshallers.canHandle(responseType)) return null
      return JsonMarshaller<Any>(moshi.adapter<Any>(responseType))
    }
  }
}

class JsonUnmarshaller(val adapter: JsonAdapter<Any>) : Unmarshaller {
  override fun unmarshal(requestHeaders: Headers, source: BufferedSource): Any? {
    // Moshi and a dropped connection both throw IOException. Reading the whole body before parsing tells them apart.
    val body = Buffer().apply { writeAll(source) }
    return try {
      adapter.fromJson(body)
    } catch (e: IOException) {
      throw BadRequestException("Can't parse request", e)
    } catch (e: IllegalStateException) {
      // Wire throws a plain IllegalStateException when a required field is missing, so only its message tells it apart
      // from server errors such as a bug in a custom JsonAdapter.
      if (e.message?.startsWith("Required field") != true) throw e
      throw BadRequestException("Can't parse request", e)
    }
  }

  @Singleton
  class Factory @Inject internal constructor(val moshi: Moshi) : Unmarshaller.Factory {
    override fun create(mediaType: MediaType, type: KType): Unmarshaller? {
      if (
        mediaType.type != MediaTypes.APPLICATION_JSON_MEDIA_TYPE.type ||
          mediaType.subtype != MediaTypes.APPLICATION_JSON_MEDIA_TYPE.subtype
      )
        return null

      if (GenericUnmarshallers.canHandle(type)) return null
      return JsonUnmarshaller(moshi.adapter<Any>(type.javaType))
    }
  }
}
