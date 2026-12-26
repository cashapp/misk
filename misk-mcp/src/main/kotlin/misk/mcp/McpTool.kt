@file:Suppress("PropertyName", "LocalVariableName")

package misk.mcp

import kotlin.reflect.KType
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import misk.annotation.ExperimentalMiskApi
import misk.mcp.internal.generateJsonSchema
import misk.mcp.internal.typeArguments
import misk.mcp.protocol.CallToolRequest
import misk.mcp.protocol.CallToolResult
import misk.mcp.protocol.ContentBlock
import misk.mcp.protocol.EmptyJsonObject
import misk.mcp.protocol.Icon
import misk.mcp.protocol.InputRequiredResult
import misk.mcp.protocol.TextContent
import misk.mcp.protocol.ToolResponse
import misk.mcp.protocol.ToolSchema

/**
 * Base class for tools in the Model Context Protocol (MCP) specification with type-safe input handling.
 *
 * This abstract class represents a tool that can be exposed through an MCP server, allowing AI models and other clients
 * to discover and invoke functionality. Tools are one of the core primitives in MCP, enabling models to perform actions
 * and retrieve information from external systems.
 *
 * The MCP specification defines tools as discrete pieces of functionality that can be called by clients with structured
 * inputs and return structured outputs. Each tool must have a unique name within its server context and provide a JSON
 * schema describing its expected input parameters.
 *
 * ## Key Features
 * - **Type-safe input handling**: Input is automatically deserialized to the specified type [I]
 * - **Automatic schema generation**: Input schema is generated from the Kotlin class definition
 * - **Type-safe result handling**: Results are wrapped in [ToolResult] sealed interface
 * - **Flexible output formats**: Support for prompt content or structured data (see [StructuredMcpTool])
 *
 * ## Implementation Requirements
 *
 * Implementations must:
 * - Provide a unique [name] within the server context
 * - Include a human-readable [description] explaining the tool's purpose
 * - Specify the input type parameter [I] which must be a serializable data class
 * - Implement the [handle] function to process typed inputs and return [ToolResult]
 *
 * ## Registration
 *
 * Tools should be registered with an MCP server using [McpToolModule]:
 * ```kotlin
 * // In your Guice module configuration
 * install(McpToolModule.create<MyCustomTool>("myServerName"))
 * ```
 *
 * ## Example Implementation
 *
 * ```kotlin
 * // Define input as a data class
 * @Serializable
 * data class CalculatorInput(
 *   val operation: String,
 *   val a: Double,
 *   val b: Double
 * )
 *
 * @Singleton
 * class CalculatorTool @Inject constructor() : McpTool<CalculatorInput>() {
 *   override val name = "calculator"
 *   override val description = "Performs basic arithmetic operations"
 *
 *   override suspend fun handle(input: CalculatorInput): ToolResult {
 *     val result = when (input.operation) {
 *       "add" -> input.a + input.b
 *       "subtract" -> input.a - input.b
 *       "multiply" -> input.a * input.b
 *       "divide" -> {
 *         if (input.b == 0.0) {
 *           return ToolResult(
 *             TextContent("Error: Division by zero"),
 *             isError = true
 *           )
 *         }
 *         input.a / input.b
 *       }
 *       else -> return ToolResult(
 *         TextContent("Unknown operation: ${input.operation}"),
 *         isError = true
 *       )
 *     }
 *
 *     return ToolResult(
 *       TextContent("Result: $result")
 *     )
 *   }
 * }
 * ```
 *
 * ## Working with ToolResult
 *
 * The [ToolResult] sealed interface provides type-safe result handling:
 * ```kotlin
 * // Return a simple text result
 * return ToolResult(TextContent("Success!"))
 *
 * // Return multiple content items
 * return ToolResult(
 *   TextContent("Processing complete"),
 *   ImageContent(base64Data = imageData, mimeType = "image/png")
 * )
 *
 * // Return an error result
 * return ToolResult(
 *   TextContent("Failed to process request: $errorMessage"),
 *   isError = true
 * )
 *
 * // Include metadata
 * return ToolResult(
 *   TextContent("Result with metadata"),
 *   _meta = JsonObject(mapOf("processTime" to JsonPrimitive(123)))
 * )
 * ```
 *
 * @param I The input type for this tool, must be a serializable data class
 * @see StructuredMcpTool for tools that return structured data
 * @see <a href="https://modelcontextprotocol.io/specification/2025-06-18">MCP Specification</a>
 * @see McpToolModule for registration and dependency injection
 */
@ExperimentalMiskApi
abstract class McpTool<I : Any> {
  /**
   * The unique identifier for this tool within the MCP server context.
   *
   * Must be unique among all tools registered with the same server instance. Should use lowercase letters, numbers, and
   * underscores for consistency.
   */
  abstract val name: String

  /**
   * Human-readable description of what this tool does.
   *
   * This description is exposed to clients and AI models to help them understand when and how to use this tool. Should
   * be clear and concise, explaining the tool's purpose and expected behavior.
   */
  abstract val description: String

  /**
   * Human-readable title for this tool.
   *
   * Provides a user-friendly display name for the tool that may be shown in user interfaces. Defaults to the tool's
   * [name] if not overridden.
   */
  open val title: String
    get() = name

  /** Icons a client may show for this tool. */
  open val icons: List<Icon> = emptyList()

  /**
   * Hint indicating whether this tool performs read-only operations.
   *
   * When true, indicates that the tool only reads data and does not modify any state. This can be used by clients to
   * optimize caching or to provide appropriate UI indicators. Defaults to false, indicating the tool may modify state.
   */
  open val readOnlyHint: Boolean = false

  /**
   * Hint indicating whether this tool performs destructive operations.
   *
   * When true, indicates that the tool may delete, overwrite, or otherwise destructively modify data. Clients may use
   * this hint to show warnings or require confirmation before invoking the tool. Defaults to true for safety.
   *
   * Note: This hint is only relevant when [readOnlyHint] is false. Read-only tools are inherently non-destructive.
   */
  open val destructiveHint: Boolean = true

  /**
   * Hint indicating whether this tool is idempotent.
   *
   * When true, indicates that calling the tool multiple times with the same input will produce the same result and have
   * the same effect as calling it once. This can be useful for retry logic and error recovery. Defaults to false.
   *
   * Note: This hint is only relevant when [readOnlyHint] is false. Read-only tools are inherently idempotent since they
   * don't modify state.
   */
  open val idempotentHint: Boolean = false

  /**
   * Hint indicating whether this tool operates in an open-world context.
   *
   * When true, indicates that the tool may interact with external systems or resources that are not fully controlled or
   * predictable (e.g., network services, file systems). When false, indicates the tool operates in a closed,
   * predictable environment. Defaults to true.
   */
  open val openWorldHint: Boolean = true

  /** Tool metadata that will be included in the tool definition. */
  open val meta: JsonObject? = null

  internal val inputSchema: ToolSchema by lazy {
    val schema = inputType.generateJsonSchema()
    ToolSchema(
      properties = requireNotNull(schema["properties"] as? JsonObject) { "Input schema must have properties defined" },
      required =
        requireNotNull(schema["required"] as? JsonArray) { "Input schema must have required properties defined" }
          .map { it.jsonPrimitive.content },
    )
  }

  internal open val outputSchema: ToolSchema? = null

  @OptIn(InternalSerializationApi::class)
  internal suspend fun handler(request: CallToolRequest): ToolResponse {
    val parsedInput =
      try {
        (request.arguments ?: EmptyJsonObject).decode(inputType.serializer().cast<I>())
      } catch (e: SerializationException) {
        return invalidInput(e)
      } catch (e: IllegalArgumentException) {
        return invalidInput(e)
      }
    return handle(parsedInput).toResponse()
  }

  private fun invalidInput(e: Exception) =
    CallToolResult.error("Failed to parse input for tool '$name'. Expected input type: $inputType. Error: ${e.message}")

  sealed interface ToolResult {
    val isError: Boolean
    val _meta: JsonObject
  }

  @ConsistentCopyVisibility
  data class PromptToolResult
  internal constructor(val result: List<ContentBlock>, override val isError: Boolean, override val _meta: JsonObject) :
    ToolResult

  protected fun ToolResult(
    vararg results: ContentBlock,
    isError: Boolean = false,
    _meta: JsonObject = EmptyJsonObject,
  ): ToolResult = ToolResult(results.toList(), isError, _meta)

  protected inline fun <reified T : Any> ToolResult(
    vararg results: ContentBlock,
    isError: Boolean = false,
    _meta: T? = null,
  ): ToolResult = ToolResult(results.toList(), isError, _meta.encode())

  protected fun ToolResult(
    result: List<ContentBlock>,
    isError: Boolean = false,
    _meta: JsonObject = EmptyJsonObject,
  ): ToolResult = PromptToolResult(result = result, isError = isError, _meta = _meta)

  protected inline fun <reified T : Any> ToolResult(
    results: List<ContentBlock>,
    isError: Boolean = false,
    _meta: T? = null,
  ): ToolResult = ToolResult(results, isError, _meta.encode())

  /** Ends this call by asking the client for more input. See [misk.mcp.inputRequired]. */
  @ConsistentCopyVisibility
  data class InputRequiredToolResult @PublishedApi internal constructor(val result: InputRequiredResult) : ToolResult {
    override val isError: Boolean
      get() = false

    override val _meta: JsonObject
      get() = result.meta ?: EmptyJsonObject
  }

  /**
   * Asks the client for the input that [block] requests, then to call this tool again. Return its result from [handle].
   * See [misk.mcp.inputRequired].
   */
  protected suspend fun inputRequired(block: InputRequests.() -> Unit): ToolResult =
    InputRequiredToolResult(misk.mcp.inputRequired(block))

  /** Like [inputRequired], and also hands [state] to the next round, where [requestState] returns it. */
  protected suspend inline fun <reified S : Any> inputRequired(
    state: S,
    noinline block: InputRequests.() -> Unit = {},
  ): ToolResult = InputRequiredToolResult(misk.mcp.inputRequired(state, block))

  /** Converts [result] as the server does, for [misk.mcp.testing.callForTest]. */
  internal fun encodeResult(result: ToolResult): ToolResponse = result.toResponse()

  private fun ToolResult.toResponse(): ToolResponse =
    when (this) {
      is InputRequiredToolResult -> result
      is PromptToolResult -> {
        // The spec requires structured results from a tool with an output schema, except for errors
        check(isError || outputSchema == null) {
          "Tool '$name' has an output schema, so it must return structured output unless isError is set"
        }
        CallToolResult(content = result, isError = isError, meta = _meta)
      }
      is StructuredMcpTool.StructuredToolResult<*> ->
        CallToolResult(
          // For backwards compatibility
          // See: [https://modelcontextprotocol.io/specification/2025-06-18/server/tools#structured-content]
          content = listOf(TextContent(structuredContent.toString())),
          structuredContent = structuredContent,
          isError = isError,
          meta = _meta,
        )
    }

  /**
   * Handles a tool invocation with the typed [input].
   *
   * Subclasses must override this method to implement tool behavior. Read the request's `_meta` with [requestMeta].
   *
   * Return a result with `isError = true` for a failure the model should see. Throw [misk.mcp.protocol.McpException] to
   * end the request with a JSON-RPC error instead. Any other exception becomes an `isError` result.
   */
  abstract suspend fun handle(input: I): ToolResult

  private val inputType: KType by lazy {
    checkNotNull(typeArguments(javaClass, McpTool::class.java).single()) {
      "${javaClass.name} must fix the input type of McpTool to a class"
    }
  }
}

/**
 * Extended MCP tool class that supports structured output in addition to prompt content.
 *
 * This class extends [McpTool] to provide type-safe structured output handling, allowing tools to return strongly-typed
 * data structures that can be consumed by AI models and other clients. The structured output is automatically
 * serialized to JSON and included in the MCP response.
 *
 * ## Key Features
 * - **Type-safe output**: Output is strongly typed using the [O] type parameter
 * - **Automatic output schema generation**: Output schema is generated from the Kotlin class definition
 * - **Dual output format**: Returns both text representation and structured JSON data
 * - **Full type safety**: Both input and output are type-checked at compile time
 *
 * ## When to Use StructuredMcpTool
 *
 * Use `StructuredMcpTool` when:
 * - Your tool returns complex data that AI models need to parse and understand
 * - You want to provide structured data that can be consumed programmatically
 * - The output has a well-defined schema that should be documented
 * - You need type safety for both input and output
 *
 * Use regular `McpTool` when:
 * - Your tool returns simple text or media content
 * - The output is primarily for human consumption
 * - The output structure is dynamic or varies significantly
 *
 * ## Example Implementation
 *
 * ```kotlin
 * // Define input and output as data classes
 * @Serializable
 * data class WeatherInput(
 *   val city: String,
 *   val units: String = "celsius"
 * )
 *
 * @Serializable
 * data class WeatherOutput(
 *   val city: String,
 *   val temperature: Double,
 *   val humidity: Int,
 *   val conditions: String,
 *   val windSpeed: Double,
 *   val units: String
 * )
 *
 * @Singleton
 * class WeatherTool @Inject constructor(
 *   private val weatherService: WeatherService
 * ) : StructuredMcpTool<WeatherInput, WeatherOutput>() {
 *   override val name = "get_weather"
 *   override val description = "Get current weather conditions for a city"
 *
 *   override suspend fun handle(input: WeatherInput): ToolResult {
 *     return try {
 *       val weatherData = weatherService.getCurrentWeather(input.city, input.units)
 *
 *       // Return structured data - will be serialized to JSON automatically
 *       ToolResult(
 *         WeatherOutput(
 *           city = input.city,
 *           temperature = weatherData.temp,
 *           humidity = weatherData.humidity,
 *           conditions = weatherData.description,
 *           windSpeed = weatherData.windSpeed,
 *           units = input.units
 *         )
 *       )
 *     } catch (e: CityNotFoundException) {
 *       // Can still return prompt content for errors
 *       ToolResult(
 *         TextContent("City '${input.city}' not found"),
 *         isError = true
 *       )
 *     }
 *   }
 * }
 * ```
 *
 * ## Complex Example with Mixed Output
 *
 * ```kotlin
 * @Serializable
 * data class AnalysisInput(
 *   val datasetId: String,
 *   val metrics: List<String>
 * )
 *
 * @Serializable
 * data class AnalysisOutput(
 *   val datasetId: String,
 *   val results: Map<String, Double>,
 *   val summary: Summary,
 *   val generatedAt: String
 * ) {
 *   @Serializable
 *   data class Summary(
 *     val totalRecords: Int,
 *     val processingTime: Long,
 *     val warnings: List<String> = emptyList()
 *   )
 * }
 *
 * @Singleton
 * class DataAnalysisTool @Inject constructor(
 *   private val analyzer: DataAnalyzer
 * ) : StructuredMcpTool<AnalysisInput, AnalysisOutput>() {
 *   override val name = "analyze_dataset"
 *   override val description = "Perform statistical analysis on a dataset"
 *
 *   override suspend fun handle(input: AnalysisInput): ToolResult {
 *     val startTime = System.currentTimeMillis()
 *
 *     val dataset = analyzer.loadDataset(input.datasetId)
 *     val results = mutableMapOf<String, Double>()
 *     val warnings = mutableListOf<String>()
 *
 *     for (metric in input.metrics) {
 *       try {
 *         results[metric] = analyzer.calculate(dataset, metric)
 *       } catch (e: UnsupportedMetricException) {
 *         warnings.add("Metric '$metric' is not supported")
 *       }
 *     }
 *
 *     if (results.isEmpty()) {
 *       return ToolResult(
 *         TextContent("No valid metrics could be calculated"),
 *         isError = true
 *       )
 *     }
 *
 *     return ToolResult(
 *       AnalysisOutput(
 *         datasetId = input.datasetId,
 *         results = results,
 *         summary = AnalysisOutput.Summary(
 *           totalRecords = dataset.size,
 *           processingTime = System.currentTimeMillis() - startTime,
 *           warnings = warnings
 *         ),
 *         generatedAt = Instant.now().toString()
 *       ),
 *       _meta = JsonObject(mapOf(
 *         "version" to JsonPrimitive("1.0"),
 *         "analyzer" to JsonPrimitive("statistical-v2")
 *       ))
 *     )
 *   }
 * }
 * ```
 *
 * ## Output Handling
 *
 * When a `StructuredMcpTool` returns a [StructuredToolResult]:
 * - The result object is serialized to JSON using kotlinx.serialization
 * - The JSON is included as both text content and structured content in the response
 * - The output schema is automatically exposed to clients for validation
 * - AI models can parse and understand the structured data format
 *
 * The spec requires structured output from a tool with an output schema, so return a [PromptToolResult] only for
 * errors, with `isError` set. A call that returns one without `isError` fails:
 * ```kotlin
 * override suspend fun handle(input: I): ToolResult {
 *   return if (someErrorCondition) {
 *     // Return prompt content for errors
 *     ToolResult(
 *       TextContent("Error message"),
 *       isError = true
 *     )
 *   } else {
 *     // Return structured data for success
 *     ToolResult(outputData)
 *   }
 * }
 * ```
 *
 * @param I The input type for this tool, must be a serializable data class
 * @param O The output type for this tool, must be a serializable data class
 * @see McpTool for the base tool implementation
 * @see <a href="https://modelcontextprotocol.io/specification/2025-06-18">MCP Specification</a>
 */
@ExperimentalMiskApi
abstract class StructuredMcpTool<I : Any, O : Any> : McpTool<I>() {

  override val outputSchema: ToolSchema by lazy {
    val schema = outputType.generateJsonSchema()
    ToolSchema(
      properties = requireNotNull(schema["properties"] as? JsonObject) { "Output schema must have properties defined" },
      required =
        requireNotNull(schema["required"] as? JsonArray) { "Output schema must have required properties defined" }
          .map { it.jsonPrimitive.content },
    )
  }

  /** [structuredContent] is [result] encoded with the tool's output type, which only the tool knows. */
  @OptIn(ExperimentalMiskApi::class)
  @ConsistentCopyVisibility
  data class StructuredToolResult<O : Any>
  internal constructor(
    val result: O,
    override val isError: Boolean,
    override val _meta: JsonObject,
    internal val structuredContent: JsonObject,
  ) : ToolResult

  protected fun ToolResult(result: O, isError: Boolean = false, _meta: JsonObject = EmptyJsonObject): ToolResult =
    StructuredToolResult(result = result, isError = isError, _meta = _meta, structuredContent = encodeOutput(result))

  protected inline fun <reified T : Any> ToolResult(result: O, isError: Boolean = false, _meta: T? = null): ToolResult =
    ToolResult(result, isError, _meta.encode())

  /** Null when no class fixes the output type, as for an anonymous class inside a generic class. */
  private val declaredOutputType: KType? by lazy { typeArguments(javaClass, StructuredMcpTool::class.java)[1] }

  private val outputType: KType
    get() =
      checkNotNull(declaredOutputType) { "${javaClass.name} must fix the output type of StructuredMcpTool to a class" }

  @OptIn(InternalSerializationApi::class)
  private fun encodeOutput(result: O): JsonObject {
    // A tool that can't name its output type, which it needs only for a schema, encodes by the result's own class
    val serializer = declaredOutputType?.serializer() ?: result::class.serializer()
    val encoded = McpJson.encodeToJsonElement(serializer.cast(), result)
    return checkNotNull(encoded as? JsonObject) {
      "Tool '$name' must return output that encodes to a JSON object, but its ${serializer.descriptor.serialName} " +
        "output encoded to $encoded"
    }
  }
}

/**
 * Convenience base class for MCP tools that require no input parameters.
 *
 * This abstract class extends [McpTool] with no input type, providing a simplified API for tools that don't accept any
 * input arguments. Subclasses implement a simpler `handle()` method with no parameters.
 *
 * ## When to Use McpToolEmptyInput
 *
 * Use this class when:
 * - Your tool doesn't need any input parameters from the client
 * - The tool performs a fixed operation (e.g., health check, status query)
 * - All necessary context is available through dependency injection
 * - You want a cleaner API without unused input parameters
 *
 * Use regular [McpTool] when:
 * - Your tool requires input parameters
 * - The operation needs configuration or arguments from the client
 *
 * ## Example Implementation
 *
 * ```kotlin
 * @Singleton
 * class ServerStatusTool @Inject constructor(
 *   private val healthChecker: HealthChecker
 * ) : McpToolEmptyInput() {
 *   override val name = "server_status"
 *   override val description = "Get current server health and status"
 *   override val readOnlyHint = true
 *
 *   override suspend fun handle(): ToolResult {
 *     val status = healthChecker.checkStatus()
 *
 *     return ToolResult(
 *       TextContent(
 *         "Server Status: ${status.state}\n" +
 *         "Uptime: ${status.uptimeSeconds}s\n" +
 *         "Active Connections: ${status.activeConnections}"
 *       )
 *     )
 *   }
 * }
 * ```
 *
 * ## Registration
 *
 * Registration is the same as for regular [McpTool]:
 * ```kotlin
 * install(McpToolModule.create<ServerStatusTool>("myServerName"))
 * ```
 *
 * @see McpTool for the base tool implementation
 * @see StructuredMcpToolEmptyInput for inputless tools with structured output
 */
@ExperimentalMiskApi
abstract class McpToolEmptyInput : McpTool<EmptyInput>() {
  final override suspend fun handle(input: EmptyInput): ToolResult = handle()

  abstract suspend fun handle(): ToolResult
}

/**
 * Convenience base class for structured MCP tools that require no input parameters.
 *
 * This abstract class extends [StructuredMcpTool] with no input type, providing a simplified API for tools that return
 * structured output but don't accept any input arguments. Subclasses implement a simpler `handle()` method with no
 * parameters.
 *
 * ## When to Use StructuredMcpToolEmptyInput
 *
 * Use this class when:
 * - Your tool returns structured, typed output but requires no input
 * - The tool performs a fixed query or data retrieval operation
 * - All necessary context is available through dependency injection
 * - You want both the clean API of no inputs and the type safety of structured outputs
 *
 * Use [McpToolEmptyInput] when:
 * - Your tool needs no input and returns simple text/media content
 * - The output doesn't have a well-defined schema
 *
 * Use [StructuredMcpTool] when:
 * - Your tool requires input parameters
 * - The operation needs configuration from the client
 *
 * ## Example Implementation
 *
 * ```kotlin
 * @Serializable
 * data class SystemMetricsOutput(
 *   val cpuUsagePercent: Double,
 *   val memoryUsedMb: Long,
 *   val memoryTotalMb: Long,
 *   val diskUsagePercent: Double,
 *   val activeThreads: Int,
 *   val timestamp: String
 * )
 *
 * @Singleton
 * class SystemMetricsTool @Inject constructor(
 *   private val metricsCollector: MetricsCollector
 * ) : StructuredMcpToolEmptyInput<SystemMetricsOutput>() {
 *   override val name = "get_system_metrics"
 *   override val description = "Retrieve current system resource utilization metrics"
 *   override val readOnlyHint = true
 *
 *   override suspend fun handle(): ToolResult {
 *     val metrics = metricsCollector.collect()
 *
 *     return ToolResult(
 *       SystemMetricsOutput(
 *         cpuUsagePercent = metrics.cpu.usagePercent,
 *         memoryUsedMb = metrics.memory.usedBytes / (1024 * 1024),
 *         memoryTotalMb = metrics.memory.totalBytes / (1024 * 1024),
 *         diskUsagePercent = metrics.disk.usagePercent,
 *         activeThreads = metrics.threads.active,
 *         timestamp = Instant.now().toString()
 *       )
 *     )
 *   }
 * }
 * ```
 *
 * ## Registration
 *
 * Registration is the same as for regular [StructuredMcpTool]:
 * ```kotlin
 * install(McpToolModule.create<SystemMetricsTool>("myServerName"))
 * ```
 *
 * @param O The output type for this tool, must be a serializable data class
 * @see StructuredMcpTool for the base structured tool implementation
 * @see McpToolEmptyInput for inputless tools with prompt content output
 */
@ExperimentalMiskApi
abstract class StructuredMcpToolEmptyInput<O : Any> : StructuredMcpTool<EmptyInput, O>() {
  final override suspend fun handle(input: EmptyInput): ToolResult = handle()

  abstract suspend fun handle(): ToolResult
}

@Serializable data object EmptyInput

/**
 * Extracts the typed result from a [McpTool.ToolResult].
 *
 * This extension function provides a convenient way to extract the strongly-typed result from a
 * [StructuredMcpTool.StructuredToolResult]. It is primarily useful in testing scenarios where you want to verify the
 * output of a [StructuredMcpTool] without dealing with the sealed interface directly.
 *
 * ## Usage
 *
 * ```kotlin
 * @Test
 * fun `test calculator tool returns correct result`() = runTest {
 *   val tool = CalculatorTool()
 *   val toolResult = tool.handle(CalculatorToolInput("ADD", 5, 3))
 *
 *   // Extract the typed result
 *   val output: CalculatorToolOutput = toolResult.result()
 *   assertEquals(8, output.result)
 * }
 * ```
 *
 * ## Type Safety
 *
 * The function uses reified type parameters to provide compile-time type checking. If the actual result type doesn't
 * match the expected type [T], an [IllegalStateException] is thrown with a descriptive error message.
 *
 * @param T The expected type of the result. Must match the output type of the [StructuredMcpTool] that produced this
 *   result.
 * @return The typed result extracted from the [misk.mcp.StructuredMcpTool.StructuredToolResult].
 * @throws IllegalStateException If this [misk.mcp.McpTool.ToolResult] is not a
 *   [misk.mcp.StructuredMcpTool.StructuredToolResult], or if the result cannot be cast to type [T].
 * @see StructuredMcpTool for creating tools with structured output
 * @see StructuredMcpTool.StructuredToolResult for the result type this function operates on
 */
@ExperimentalMiskApi
inline fun <reified T : Any> McpTool.ToolResult.result(): T =
  when (this) {
    is StructuredMcpTool.StructuredToolResult<*> -> {
      @Suppress("UNCHECKED_CAST")
      (this.result as? T)
        ?: throw IllegalStateException("Expected result of type ${T::class}, but got ${this.result::class}")
    }
    else ->
      throw IllegalStateException(
        "Expected StructuredToolResult with type ${T::class}, but got ${this::class.simpleName}"
      )
  }
