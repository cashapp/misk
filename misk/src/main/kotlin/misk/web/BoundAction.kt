package misk.web

import com.google.inject.Key
import com.google.inject.Provider
import jakarta.servlet.http.HttpServletRequest
import java.util.regex.Matcher
import kotlin.reflect.KType
import kotlin.reflect.full.findAnnotation
import misk.Action
import misk.ApplicationInterceptor
import misk.api.HttpRequest
import misk.inject.keyOf
import misk.scope.ActionScope
import misk.scope.SeedDataTransformer
import misk.security.authz.AccessInterceptor
import misk.web.actions.WebAction
import misk.web.actions.asChain
import misk.web.mediatype.MediaRange
import misk.web.mediatype.MediaTypes
import misk.web.mediatype.compareTo
import misk.web.metadata.webaction.WebActionMetadata
import okhttp3.HttpUrl
import okhttp3.MediaType
import org.slf4j.MDC

/** Decodes an HTTP request into a call to a web action, then encodes its response into an HTTP response. */
class BoundAction<A : WebAction>(
  private val scope: ActionScope,
  private val webActionProvider: Provider<A>,
  private val networkInterceptors: List<NetworkInterceptor>,
  private val applicationInterceptors: List<ApplicationInterceptor>,
  private val webActionBinding: WebActionBinding,
  private val seedDataTransformers: List<SeedDataTransformer>,
  private val documentationProvider: ProtoDocumentationProvider?,
  val pathPattern: PathPattern,
  val action: Action,
) {

  fun match(
    requestDispatchMechanism: DispatchMechanism?,
    requestContentType: MediaType?,
    requestAcceptedTypes: List<MediaRange>,
    url: HttpUrl,
  ): BoundActionMatch? {
    // Confirm the path and method matches
    val pathMatcher = pathPattern.matcher(url) ?: return null
    if (requestDispatchMechanism != action.dispatchMechanism) return null

    // Confirm the request content type matches the types we accept, and pick the most specific
    // content type match
    val requestContentTypeMatch = requestContentType?.closestMediaRangeMatch(action.acceptedMediaRanges)
    if (requestContentType != null && requestContentTypeMatch == null) return null

    // Confirm we can generate a response content type matching the set accepted by the request,
    // and pick the most specific response content type match
    val responseContentTypeMatch = action.responseContentType?.closestMediaRangeMatch(requestAcceptedTypes)
    if (action.responseContentType != null && responseContentTypeMatch == null) return null

    val acceptedMediaRange = requestContentTypeMatch?.mediaRange ?: MediaRange.ALL_MEDIA
    val requestCharsetMatch = requestContentTypeMatch?.matchesCharset ?: false

    return BoundActionMatch(
      action = this,
      pathMatcher = pathMatcher,
      acceptedMediaRange = acceptedMediaRange,
      requestCharsetMatch = requestCharsetMatch,
      responseContentType = action.responseContentType ?: MediaTypes.ALL_MEDIA_TYPE,
    )
  }

  fun matchByUrl(url: HttpUrl): BoundActionMatch? {
    val pathMatcher = pathPattern.matcher(url) ?: return null
    return BoundActionMatch(
      action = this,
      pathMatcher = pathMatcher,
      acceptedMediaRange = MediaRange.ALL_MEDIA,
      requestCharsetMatch = false,
      responseContentType = MediaTypes.ALL_MEDIA_TYPE,
    )
  }

  /** Returns true if this [BoundAction] has identical routing annotations as the provided [BoundAction]. */
  fun hasIdenticalRouting(other: BoundAction<*>): Boolean {
    if (pathPattern.pattern != other.pathPattern.pattern) {
      return false
    }
    if (action.dispatchMechanism != other.action.dispatchMechanism) {
      return false
    }
    if (action.acceptedMediaRanges != other.action.acceptedMediaRanges) {
      return false
    }
    if (action.responseContentType != other.action.responseContentType) {
      return false
    }
    return true
  }

  fun scopeAndHandle(request: HttpServletRequest, httpCall: HttpCall, pathMatcher: Matcher) {
    val initialSeedData =
      mapOf<Key<*>, Any?>(
        keyOf<HttpServletRequest>() to request,
        keyOf<HttpCall>() to httpCall,
        keyOf<HttpRequest>() to httpCall,
        keyOf<Action>() to action,
      )
    val seedData =
      seedDataTransformers.fold(initialSeedData) { seedData, interceptor -> interceptor.transform(seedData) }

    MDC.clear() // MDC should already be empty, but clear it again just in case

    try {
      scope.create(seedData).inScope { handle(httpCall, pathMatcher) }
    } finally {
      MDC.clear() // don't let any MDC tags leak to subsequent requests
    }
  }

  /**
   * Overload for non-Jetty environments (like Armeria) where HttpServletRequest is not available. Provides null for
   * HttpServletRequest in seed data.
   */
  fun scopeAndHandle(httpCall: HttpCall, pathMatcher: Matcher) {
    val initialSeedData =
      mapOf<Key<*>, Any?>(
        keyOf<HttpServletRequest>() to null,
        keyOf<HttpCall>() to httpCall,
        keyOf<HttpRequest>() to httpCall,
        keyOf<Action>() to action,
      )
    val seedData =
      seedDataTransformers.fold(initialSeedData) { seedData, interceptor -> interceptor.transform(seedData) }

    MDC.clear() // MDC should already be empty, but clear it again just in case

    try {
      scope.create(seedData).inScope { handle(httpCall, pathMatcher) }
    } finally {
      MDC.clear() // don't let any MDC tags leak to subsequent requests
    }
  }

  private fun handle(httpCall: HttpCall, pathMatcher: Matcher) {
    // Find values for all the parameters.
    val webAction = webActionProvider.get()

    // RequestBridgeInterceptor necessarily needs to be the last NetworkInterceptor run.
    val interceptors = networkInterceptors.toMutableList()
    interceptors.add(RequestBridgeInterceptor(webActionBinding, applicationInterceptors, pathMatcher, scope))

    val chain = RealNetworkChain(action, webAction, httpCall, interceptors.toList())
    chain.proceed(httpCall)
  }

  internal val metadata: WebActionMetadata by lazy {
    WebActionMetadata(
      name = action.name,
      function = action.function,
      description = action.function.findAnnotation<Description>()?.text,
      functionAnnotations = action.function.annotations,
      acceptedMediaRanges = action.acceptedMediaRanges,
      responseContentType = action.responseContentType,
      parameterTypes = action.parameterTypes,
      parameters = action.parameters,
      requestType = action.requestType,
      returnType = action.returnType,
      responseType = determineResponseType(action.returnType),
      pathPattern = pathPattern,
      applicationInterceptors = applicationInterceptors,
      networkInterceptors = networkInterceptors,
      dispatchMechanism = action.dispatchMechanism,
      allowedServices = fetchAllowedCallers(applicationInterceptors, AccessInterceptor::allowedServices),
      allowedCapabilities = fetchAllowedCallers(applicationInterceptors, AccessInterceptor::allowedCapabilities),
      documentationProvider = documentationProvider,
    )
  }

  private fun determineResponseType(returnType: KType): KType? {
    if (returnType.arguments.isNotEmpty()) {
      return returnType.arguments[0].type
    }
    return null
  }

  private fun fetchAllowedCallers(
    applicationInterceptors: List<ApplicationInterceptor>,
    allowedCallersFun: (AccessInterceptor) -> Set<String>,
  ): Set<String> {
    for (interceptor in applicationInterceptors) {
      if (interceptor is AccessInterceptor) {
        return allowedCallersFun.invoke(interceptor)
      }
    }
    return setOf()
  }

  override fun toString() = "BoundAction[$action]"
}

/** Matches a request. Can be sorted to pick the most specific match amongst a set of candidates. */
open class RequestMatch(
  private val pathPattern: PathPattern,
  private val acceptedMediaRange: MediaRange,
  private val requestCharsetMatch: Boolean,
  private val responseContentType: MediaType,
) : Comparable<RequestMatch> {

  override fun compareTo(other: RequestMatch): Int {
    // More specific path pattern comes first.
    val patternDiff = pathPattern.compareTo(other.pathPattern)
    if (patternDiff != 0) return patternDiff

    // More specific request content type comes first.
    val requestContentTypeDiff = acceptedMediaRange.compareTo(other.acceptedMediaRange)
    if (requestContentTypeDiff != 0) return requestContentTypeDiff

    // More specific response content type comes first.
    val responseContentTypeDiff = responseContentType.compareTo(other.responseContentType)
    if (responseContentTypeDiff != 0) return responseContentTypeDiff

    // Matching charset comes first.
    val requestCharsetMatchDiff = -requestCharsetMatch.compareTo(other.requestCharsetMatch)
    if (requestCharsetMatchDiff != 0) return requestCharsetMatchDiff

    return 0
  }

  override fun toString(): String = "path: $pathPattern, accepts: $acceptedMediaRange, emits: $responseContentType"
}

/** A [RequestMatch] associated with the action that matched. */
class BoundActionMatch(
  val action: BoundAction<*>,
  val pathMatcher: Matcher,
  acceptedMediaRange: MediaRange,
  requestCharsetMatch: Boolean,
  responseContentType: MediaType,
) : RequestMatch(action.pathPattern, acceptedMediaRange, requestCharsetMatch, responseContentType)

private fun MediaType.closestMediaRangeMatch(ranges: List<MediaRange>) =
  ranges.mapNotNull { it.matcher(this) }.sorted().firstOrNull()

/** True when the action accepts any media type, including the default wildcard range. */
internal fun List<MediaRange>.acceptsAllMedia(): Boolean = any { it.type == MediaRange.WILDCARD }

/**
 * True when [mediaType] matches a range the action declared. The wildcard fallback is not a declaration: a client
 * sending a type the server never named is a client error, while a declared type with no unmarshaller is a server
 * error.
 */
internal fun List<MediaRange>.matchesDeclared(mediaType: MediaType): Boolean =
  any { it.type != MediaRange.WILDCARD && it.matcher(mediaType) != null }

/**
 * Acts as the bridge between network interceptors and application interceptors.
 *
 * This expects the application chain to return a value or a Response wrapping a value. If it does, this will be written
 * to the HTTP call's response.
 */
private class RequestBridgeInterceptor(
  val webActionBinding: WebActionBinding,
  val applicationInterceptors: List<ApplicationInterceptor>,
  val pathMatcher: Matcher,
  val actionScope: ActionScope,
) : NetworkInterceptor {
  override fun intercept(chain: NetworkChain) {
    val httpCall = chain.httpCall
    val arguments = webActionBinding.beforeCall(chain.webAction, httpCall, pathMatcher)

    val applicationChain =
      chain.webAction.asChain(chain.action.function, arguments, applicationInterceptors, httpCall, actionScope)

    var returnValue = applicationChain.proceed(applicationChain.args)

    // If the return value is a boxed response, emit its status and headers.
    if (returnValue is Response<*>) {
      httpCall.statusCode = returnValue.statusCode
      httpCall.addResponseHeaders(returnValue.headers)
      val trailers = returnValue.trailers()
      returnValue = returnValue.body!!
      if (trailers?.any() == true) {
        httpCall.requireTrailers()
        trailers.map { httpCall.setResponseTrailer(it.first, it.second) }
      }
    }

    webActionBinding.afterCall(chain.webAction, httpCall, pathMatcher, returnValue)
  }
}
