package misk.web.marshal

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.Moshi
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.io.EOFException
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
import okio.ForwardingSource
import okio.buffer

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
    var sourceException: IOException? = null
    val trackedSource =
      object : ForwardingSource(source) {
        override fun read(sink: Buffer, byteCount: Long): Long =
          try {
            super.read(sink, byteCount)
          } catch (e: IOException) {
            sourceException = e
            throw e
          }
      }.buffer()
    return try {
      adapter.fromJson(trackedSource)
    } catch (e: JsonEncodingException) {
      throw BadRequestException("Can't parse request", e)
    } catch (e: EOFException) {
      if (sourceException != null) throw e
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
