package misk.mcp.internal

import com.google.inject.TypeLiteral
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import kotlin.reflect.KType
import kotlin.reflect.KTypeProjection
import kotlin.reflect.full.createType

/**
 * Returns the type arguments that [owner] passes to its supertype [target], resolved through every class in between. An
 * argument is null when no class fixes it to a class, as for an anonymous class inside a generic class.
 *
 * It reads the JVM's generic signatures rather than Kotlin reflection's supertypes, whose substitution can leave a type
 * parameter unresolved when a generic class passes it through and a subclass fixes it, depending on the versions of
 * kotlin-reflect and the compiler.
 */
internal fun typeArguments(owner: Class<*>, target: Class<*>): List<KType?> {
  val supertype = TypeLiteral.get(owner).getSupertype(target).type
  check(supertype is ParameterizedType) { "${owner.name} must pass type arguments to ${target.simpleName}" }
  return supertype.actualTypeArguments.map { it.toKType() }
}

private fun Type.toKType(): KType? =
  when (this) {
    is Class<*> -> kotlin.createType(kotlin.typeParameters.map { KTypeProjection.STAR })
    is ParameterizedType -> {
      val arguments = actualTypeArguments.map { it.toProjection() ?: return null }
      (rawType as Class<*>).kotlin.createType(arguments)
    }
    else -> null
  }

private fun Type.toProjection(): KTypeProjection? =
  when {
    this !is WildcardType -> toKType()?.let { KTypeProjection.invariant(it) }
    lowerBounds.isNotEmpty() -> lowerBounds.single().toKType()?.let { KTypeProjection.contravariant(it) }
    upperBounds.single() == Any::class.java -> KTypeProjection.STAR
    else -> upperBounds.single().toKType()?.let { KTypeProjection.covariant(it) }
  }
