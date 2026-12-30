package misk.web.actions

import com.google.inject.Provider
import jakarta.inject.Inject
import jakarta.inject.Singleton
import misk.logging.getLogger
import misk.scope.ActionScoped
import misk.security.authz.Unauthenticated
import misk.web.BoundActionMatch
import misk.web.Delete
import misk.web.DispatchMechanism
import misk.web.Get
import misk.web.HttpCall
import misk.web.Patch
import misk.web.PathParam
import misk.web.Post
import misk.web.Put
import misk.web.RequestContentType
import misk.web.Response
import misk.web.ResponseBody
import misk.web.ResponseContentType
import misk.web.jetty.WebActionsServlet
import misk.web.mediatype.MediaTypes
import misk.web.toResponseBody
import okhttp3.Headers
import okhttp3.Headers.Companion.headersOf

@Singleton
class NotFoundAction
@Inject
internal constructor(
  @JvmSuppressWildcards private val clientHttpCall: ActionScoped<HttpCall>,
  private val servletProvider: Provider<WebActionsServlet>,
) : WebAction {
  @Get("/{path:.*}")
  @Post("/{path:.*}")
  @Put("/{path:.*}")
  @Patch("/{path:.*}")
  @Delete("/{path:.*}")
  @RequestContentType(MediaTypes.ALL)
  @ResponseContentType(MediaTypes.ALL)
  @Unauthenticated
  fun notFound(@PathParam path: String): Response<ResponseBody> {
    val httpCall = clientHttpCall.get()
    val httpMethod = httpCall.dispatchMechanism.method
    val alternativeActions = urlOnlyMatches(httpCall)
    // If there are any actions that match on URL the client is likely using the wrong
    // content type or the wrong method, so we'll return a 405 (wrong method), 406 (the
    // response type isn't acceptable) or 415 (wrong request media type).
    val statusCode =
      when {
        alternativeActions.isEmpty() -> 404
        alternativeActions.none { it.action.action.dispatchMechanism.method == httpMethod } -> 405
        alternativeActions.any { it.matchesMethodAndContentType(httpCall) } -> 406
        else -> 415
      }
    val headers =
      Headers.Builder()
        .add("Content-Type", MediaTypes.TEXT_PLAIN_UTF8)
        .apply { if (statusCode == 405) add("Allow", allowedMethods(alternativeActions)) }
        .build()

    return Response(
      body = notFoundMessage(path, alternativeActions, httpCall).toResponseBody(),
      headers = headers,
      statusCode = statusCode,
    )
  }

  /** Returns true if only the `Accept` header can have kept this action from handling the call. */
  private fun BoundActionMatch.matchesMethodAndContentType(httpCall: HttpCall): Boolean {
    val candidate = action.action
    if (candidate.dispatchMechanism != httpCall.dispatchMechanism) return false
    val contentType = httpCall.contentType() ?: return true
    return candidate.acceptedMediaRanges.any { it.matcher(contentType) != null }
  }

  private fun allowedMethods(alternativeActions: List<BoundActionMatch>): String =
    alternativeActions
      .flatMap {
        val dispatchMechanism = it.action.action.dispatchMechanism
        // HEAD requests are dispatched to GET actions.
        if (dispatchMechanism == DispatchMechanism.GET) listOf("GET", "HEAD") else listOf(dispatchMechanism.method)
      }
      .distinct()
      .joinToString()

  /**
   * Generates a message for a client that hints what may have been wrong with their request.
   *
   * Alternatives are described from [misk.Action] rather than [misk.web.BoundAction.metadata], which reflects over
   * request and response types and can take seconds to build for large protos.
   */
  private fun notFoundMessage(path: String, alternativeActions: List<BoundActionMatch>, httpCall: HttpCall) =
    buildString {
      append("Nothing found at /$path.\n\n")
      append("Received:\n")
      append("${httpCall.dispatchMechanism.method} /$path\n")
      for (accept in httpCall.accepts()) {
        append("Accept: $accept\n")
      }
      val contentType = httpCall.contentType()
      if (contentType != null) {
        append("Content-Type: $contentType\n")
      }

      for (element in alternativeActions) {
        append("\n")
        val action = element.action.action
        append("Alternative:\n")
        append("${action.dispatchMechanism.method} ${element.action.pathPattern}\n")
        append("Accept: ${action.responseContentType}\n")
        for (requestContentType in action.acceptedMediaRanges) {
          append("Content-Type: $requestContentType\n")
        }
      }
    }

  private fun urlOnlyMatches(httpCall: HttpCall): List<BoundActionMatch> {
    val boundActions = servletProvider.get().boundActions
    return boundActions
      .mapNotNull { it.matchByUrl(httpCall.url) }
      .filterNot { it.action.pathPattern.matchesWildcardPath }
  }

  companion object {
    private val logger = getLogger<NotFoundAction>()

    fun response(path: String): Response<ResponseBody> {
      logger.info("Nothing found at /$path")
      return Response(
        body = "Nothing found at /$path".toResponseBody(),
        headers = headersOf("Content-Type", MediaTypes.TEXT_PLAIN_UTF8),
        statusCode = 404,
      )
    }
  }
}
