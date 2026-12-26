package misk.mcp.internal

import kotlin.reflect.KClass
import kotlin.reflect.KClassifier
import kotlin.reflect.KFunction
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.javaMethod
import misk.annotation.ExperimentalMiskApi
import misk.mcp.McpTool
import misk.mcp.McpToolEmptyInput
import misk.mcp.StructuredMcpTool
import misk.mcp.StructuredMcpToolEmptyInput

/** Finds the `handle` function that [McpTool] invokes for a tool class. */
@OptIn(ExperimentalMiskApi::class)
internal object McpToolEntryPoint {
  val BASE_TOOL_CLASSES: Set<KClass<*>> =
    setOf(
      Any::class,
      McpTool::class,
      StructuredMcpTool::class,
      McpToolEmptyInput::class,
      StructuredMcpToolEmptyInput::class,
    )

  /**
   * The `handle` that [McpTool] invokes for a tool: `handle(input)`, followed to `handle()` for the built-in
   * empty-input bridges. Returns the most-derived override.
   */
  fun of(toolClass: KClass<*>): KFunction<*> {
    val handles = toolClass.memberFunctions.filter { isEntryPoint(it, inputType(toolClass)) }
    val invoked = handles.singleOrNull { it.valueParameters.size == 1 }
    val handle =
      if (invoked?.javaMethod?.declaringClass?.kotlin in EMPTY_INPUT_BRIDGES) {
        handles.singleOrNull { it.valueParameters.isEmpty() }
      } else {
        invoked
      }
    return handle ?: error("Cannot find the handle() that MCP invokes for ${toolClass.qualifiedName}")
  }

  private val EMPTY_INPUT_BRIDGES: Set<KClass<*>> = setOf(McpToolEmptyInput::class, StructuredMcpToolEmptyInput::class)

  fun inputType(toolClass: KClass<*>): KClassifier? =
    typeArguments(toolClass.java, McpTool::class.java).single()?.classifier

  /** Whether [function] is a `handle` overload that MCP may invoke, rather than an unrelated overload. */
  fun isEntryPoint(function: KFunction<*>, inputType: KClassifier?): Boolean {
    if (function.name != "handle") return false
    val parameters = function.valueParameters
    return when (parameters.size) {
      0 -> true
      1 -> parameters[0].type.classifier.let { it == inputType || it is KTypeParameter }
      else -> false
    }
  }
}
