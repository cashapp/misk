package misk.web.interceptors

import jakarta.inject.Inject
import jakarta.inject.Singleton
import misk.Action
import misk.web.NetworkChain
import misk.web.NetworkInterceptor

/** Sends `X-Content-Type-Options: nosniff` so browsers do not sniff a body as HTML. */
internal class NosniffInterceptor : NetworkInterceptor {
  override fun intercept(chain: NetworkChain) {
    if (chain.httpCall.responseHeaders["X-Content-Type-Options"] == null) {
      chain.httpCall.setResponseHeader("X-Content-Type-Options", "nosniff")
    }
    chain.proceed(chain.httpCall)
  }

  @Singleton
  class Factory @Inject constructor() : NetworkInterceptor.Factory {
    override fun create(action: Action): NetworkInterceptor = NosniffInterceptor()
  }
}
