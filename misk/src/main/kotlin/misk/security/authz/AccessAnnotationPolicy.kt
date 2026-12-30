package misk.security.authz

import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi

/**
 * The caller requirements declared by a function's access annotations, evaluated with the rules [AccessInterceptor]
 * applies to web actions.
 *
 * A caller is authorized if it is [MiskCaller.allowAll], or if it matches any allowed service or holds any allowed
 * capability across all [entries]. [AccessAnnotationEntry.allowAnyService] admits every service that is not in
 * [excludeFromAllowAnyService], and [AccessAnnotationEntry.allowAnyUser] admits every user. When no entry allows
 * anyone, every other caller is denied.
 */
@ExperimentalMiskApi
class AccessAnnotationPolicy(
  val entries: List<AccessAnnotationEntry>,
  private val excludeFromAllowAnyService: Set<String> = emptySet(),
) {
  val allowedServices: Set<String> = entries.flatMap { it.services }.toSet()
  val allowedCapabilities: Set<String> = entries.flatMap { it.capabilities }.toSet()
  val allowAnyService: Boolean = entries.any { it.allowAnyService }
  val allowAnyUser: Boolean = entries.any { it.allowAnyUser }

  /** True if only [MiskCaller.allowAll] callers are authorized. */
  val deniesAll: Boolean
    get() = allowedServices.isEmpty() && allowedCapabilities.isEmpty() && !allowAnyService && !allowAnyUser

  fun isAuthorized(caller: MiskCaller): Boolean {
    if (caller.allowAll) return true

    if (deniesAll) return false

    if (allowAnyService && caller.service != null && !excludeFromAllowAnyService.contains(caller.service)) {
      return true
    }

    if (allowAnyUser && caller.user != null) {
      return true
    }

    return caller.hasCapability(allowedCapabilities) || caller.isService(allowedServices)
  }

  companion object {
    /**
     * Returns the [AccessAnnotationEntry] for each [Authenticated] annotation, and each annotation with a registered
     * entry, in [annotations]. Other annotations, including [Unauthenticated], are ignored.
     */
    fun entriesFor(
      annotations: List<Annotation>,
      registeredEntries: Collection<AccessAnnotationEntry>,
    ): List<AccessAnnotationEntry> =
      annotations.mapNotNull { annotation ->
        if (annotation is Authenticated) {
          annotation.toAccessAnnotationEntry()
        } else {
          registeredEntries.find { it.annotation == annotation.annotationClass }
        }
      }

    private fun Authenticated.toAccessAnnotationEntry() =
      AccessAnnotationEntry(
        annotation = Authenticated::class,
        services = services.toList(),
        capabilities = capabilities.toList(),
        allowAnyService = allowAnyService,
        allowAnyUser = allowAnyUser,
      )
  }
}
