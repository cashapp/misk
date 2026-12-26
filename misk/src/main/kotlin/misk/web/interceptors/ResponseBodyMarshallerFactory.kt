package misk.web.interceptors

import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlin.reflect.KType
import misk.Action
import misk.web.marshal.GenericMarshallers
import misk.web.marshal.Marshaller
import okhttp3.MediaType

@Singleton
class ResponseBodyMarshallerFactory
@Inject
internal constructor(@JvmSuppressWildcards private val marshallerFactories: List<Marshaller.Factory>) {
  /** Returns a marshaller for [action], or null if it has no response to marshal. */
  fun create(action: Action): Marshaller<Any> {
    // `*/*` is a media range, not a media type. Treat it like an unknown type so the response
    // does not carry `Content-Type: */*`.
    val responseMediaType = action.responseContentType?.takeUnless { it.isWildcard() }
    if (responseMediaType == null) {
      return genericMarshallerFor(null, action.returnType)
    }

    return create(responseMediaType, action.returnType)
  }

  fun create(responseMediaType: MediaType, type: KType): Marshaller<Any> {
    return marshallerFactories.firstNotNullOfOrNull { it.create(responseMediaType, type) }
      ?: genericMarshallerFor(responseMediaType, type)
  }

  private fun genericMarshallerFor(mediaType: MediaType?, type: KType): Marshaller<Any> {
    return GenericMarshallers.from(mediaType, type)
      ?: throw IllegalArgumentException("no marshaller for $mediaType as $type")
  }
}

internal fun MediaType.isWildcard(): Boolean = type == "*" && subtype == "*"
