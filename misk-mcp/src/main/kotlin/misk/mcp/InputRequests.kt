package misk.mcp

import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import misk.annotation.ExperimentalMiskApi
import misk.mcp.internal.McpEra
import misk.mcp.internal.McpRequestContext
import misk.mcp.internal.RequestState
import misk.mcp.protocol.BooleanSchema
import misk.mcp.protocol.ElicitRequest
import misk.mcp.protocol.ElicitRequestFormParams
import misk.mcp.protocol.ElicitRequestParams
import misk.mcp.protocol.ElicitRequestURLParams
import misk.mcp.protocol.ElicitResult
import misk.mcp.protocol.EmptyJsonObject
import misk.mcp.protocol.InputRequest
import misk.mcp.protocol.InputRequiredResult
import misk.mcp.protocol.IntegerSchema
import misk.mcp.protocol.McpException
import misk.mcp.protocol.McpMethod
import misk.mcp.protocol.NumberSchema
import misk.mcp.protocol.PrimitiveSchemaDefinition
import misk.mcp.protocol.RPCError
import misk.mcp.protocol.RequestedSchema
import misk.mcp.protocol.StringSchema
import misk.mcp.protocol.UntitledSingleSelectEnumSchema

/*
 * Multi round-trip requests (MRTR): a tool, prompt or resource asks the client for more input by returning the result
 * of inputRequired(). The client collects the input, usually from the user, and sends the same request again with the
 * responses, which the handler reads with inputResponse():
 *
 * ```kotlin
 * override suspend fun handle(input: Input): ToolResult {
 *   val answer = inputResponse<Nickname>("nickname") ?: return inputRequired {
 *     elicit<Nickname>("nickname", "What should I call you?")
 *   }
 *   return when (answer) {
 *     is ElicitResponse.Accepted -> ToolResult(TextContent("Hello, ${answer.content.nickname}!"))
 *     ElicitResponse.Declined, ElicitResponse.Cancelled -> ToolResult(TextContent("Hello!"))
 *   }
 * }
 * ```
 *
 * Each round runs the handler from the start, so work done before inputRequired() runs again. To carry results
 * between rounds, pass a state to inputRequired() and read it back with requestState(). The server signs the state;
 * see McpServerConfig.request_state_key.
 *
 * Only tools/call, prompts/get and resources/read can require input, and only from MCP 2026-07-28 clients. For older
 * clients, a tool call returns an error result and a prompt or resource request a -32021 error.
 */

/** The user's response to an elicitation. */
@ExperimentalMiskApi
sealed interface ElicitResponse<out T : Any> {
  /** The user submitted [content]. A URL elicitation, whose response has no content, accepts with [Unit]. */
  data class Accepted<out T : Any>(val content: T) : ElicitResponse<T>

  data object Declined : ElicitResponse<Nothing>

  /** The user dismissed the request without choosing. */
  data object Cancelled : ElicitResponse<Nothing>
}

/** The input requests of an [inputRequired] round, by key. */
@ExperimentalMiskApi
class InputRequests internal constructor() {
  internal val requests: MutableMap<String, InputRequest> = linkedMapOf()

  /** Asks the user to fill in a form whose fields are [T]'s properties: strings, numbers, booleans and enums. */
  inline fun <reified T : Any> elicit(key: String, message: String) {
    elicit(key, ElicitRequestFormParams(message = message, requestedSchema = typeOf<T>().toRequestedSchema()))
  }

  /** Sends the user to [url], for input that must not pass through the client, such as a credential. */
  fun elicitUrl(key: String, message: String, url: String) {
    elicit(key, ElicitRequestURLParams(message = message, url = url))
  }

  fun elicit(key: String, params: ElicitRequestParams) {
    requests[key] = ElicitRequest(params)
  }
}

/**
 * Returns the client's response to the input request [key] of the previous round, or null when there is none, as on the
 * first round.
 *
 * @throws McpException with `-32602` when the response doesn't decode as an elicitation result with [T] content. The
 *   request ends with that error.
 */
@ExperimentalMiskApi
suspend inline fun <reified T : Any> inputResponse(key: String): ElicitResponse<T>? =
  decodeInputResponse(key, serializer<T>())

@PublishedApi
@OptIn(ExperimentalMiskApi::class)
internal suspend fun <T : Any> decodeInputResponse(key: String, deserializer: KSerializer<T>): ElicitResponse<T>? {
  val response = currentCoroutineContext()[McpRequestContext]?.inputResponses?.get(key) ?: return null
  return try {
    val result = McpJson.decodeFromJsonElement(ElicitResult.serializer(), response)
    when (result.action) {
      ElicitResult.Action.Accept ->
        ElicitResponse.Accepted(McpJson.decodeFromJsonElement(deserializer, result.content ?: EmptyJsonObject))
      ElicitResult.Action.Decline -> ElicitResponse.Declined
      ElicitResult.Action.Cancel -> ElicitResponse.Cancelled
    }
  } catch (e: SerializationException) {
    throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "Invalid input response '$key': ${e.message}")
  } catch (e: IllegalArgumentException) {
    throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "Invalid input response '$key': ${e.message}")
  }
}

/**
 * Returns the state passed to [inputRequired] in the previous round, or null on the first round.
 *
 * @throws McpException with `-32602` when the state doesn't decode as [S], as when its shape changed during a deploy.
 *   The request ends with that error.
 */
@ExperimentalMiskApi suspend inline fun <reified S : Any> requestState(): S? = decodeRequestState(serializer<S>())

@PublishedApi
@OptIn(ExperimentalMiskApi::class)
internal suspend fun <S : Any> decodeRequestState(deserializer: KSerializer<S>): S? {
  val context = currentCoroutineContext()[McpRequestContext]
  val state = (context?.requestState as? RequestState.Verified)?.state ?: return null
  return try {
    McpJson.decodeFromJsonElement(deserializer, state)
  } catch (e: SerializationException) {
    throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "Invalid requestState: ${e.message}")
  } catch (e: IllegalArgumentException) {
    throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "Invalid requestState: ${e.message}")
  }
}

/**
 * Asks the client for the input that [block] requests, then to send the request again. Return the result from a prompt
 * or resource handler; tools return [McpTool.inputRequired] instead.
 *
 * @throws McpException with `-32021` when the client lacks the elicitation modes that [block] requests. The request
 *   ends with that error.
 */
@ExperimentalMiskApi
suspend fun inputRequired(block: InputRequests.() -> Unit): InputRequiredResult = inputRequiredResult(null, block)

/**
 * Like [inputRequired], and also hands [state] to the next round, where [requestState] returns it. The client can't
 * read or change the state, and it expires after 10 minutes.
 */
@ExperimentalMiskApi
suspend inline fun <reified S : Any> inputRequired(
  state: S,
  noinline block: InputRequests.() -> Unit = {},
): InputRequiredResult = inputRequiredResult(McpJson.encodeToJsonElement(serializer<S>(), state), block)

@PublishedApi
@OptIn(ExperimentalMiskApi::class)
internal suspend fun inputRequiredResult(state: JsonElement?, block: InputRequests.() -> Unit): InputRequiredResult {
  val context =
    currentCoroutineContext()[McpRequestContext] ?: error("inputRequired() must be called from an MCP handler")
  check(context.request.method in INPUT_METHODS) {
    "Only tools/call, prompts/get and resources/read can require input, not ${context.request.method}"
  }
  val requests = InputRequests().apply(block).requests.toMap()
  // A legacy client can't answer, and the dispatcher turns the result into an error, so its capabilities don't matter
  if (context.era == McpEra.Modern) checkElicitationCapabilities(context, requests.values)
  val requestState =
    state?.let {
      val codec =
        checkNotNull(context.stream.server.requestStateCodec) {
          "Set request_state_key in the config of MCP server ${context.stream.server.name} to pass a requestState"
        }
      codec.seal(it, context.binding)
    }
  return InputRequiredResult(inputRequests = requests.ifEmpty { null }, requestState = requestState)
}

private fun checkElicitationCapabilities(context: McpRequestContext, requests: Collection<InputRequest>) {
  val elicitation = context.meta?.clientCapabilities?.elicitation
  val modes = requests.filterIsInstance<ElicitRequest>().map { it.params.mode }.toSet()
  val missing =
    modes.filter { mode ->
      when (mode) {
        ElicitRequestFormParams.MODE -> elicitation?.supportsForm != true
        else -> elicitation?.supportsUrl != true
      }
    }
  if (missing.isNotEmpty()) {
    throw McpException(
      code = RPCError.ErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY,
      message = "The client must support elicitation (${missing.joinToString()})",
      data =
        JsonObject(
          mapOf(
            "requiredCapabilities" to
              JsonObject(mapOf("elicitation" to JsonObject(missing.associateWith { JsonObject(emptyMap()) })))
          )
        ),
    )
  }
}

private val INPUT_METHODS = setOf(McpMethod.TOOLS_CALL, McpMethod.PROMPTS_GET, McpMethod.RESOURCES_READ)

/** Builds an elicitation form schema from the properties of a serializable class. */
@PublishedApi
@OptIn(ExperimentalSerializationApi::class)
internal fun KType.toRequestedSchema(): RequestedSchema {
  val descriptor = serializer().descriptor
  val properties = linkedMapOf<String, PrimitiveSchemaDefinition>()
  val required = mutableListOf<String>()

  for (index in 0 until descriptor.elementsCount) {
    val name = descriptor.getElementName(index)
    val element = descriptor.getElementDescriptor(index)
    val description = descriptor.getElementAnnotations(index).filterIsInstance<Description>().firstOrNull()?.value

    properties[name] =
      when (element.kind) {
        SerialKind.ENUM ->
          UntitledSingleSelectEnumSchema(
            enumValues = (0 until element.elementsCount).map { element.getElementName(it) },
            description = description,
          )
        PrimitiveKind.INT,
        PrimitiveKind.LONG,
        PrimitiveKind.SHORT,
        PrimitiveKind.BYTE -> IntegerSchema(description = description)
        PrimitiveKind.FLOAT,
        PrimitiveKind.DOUBLE -> NumberSchema(description = description)
        PrimitiveKind.BOOLEAN -> BooleanSchema(description = description)
        else -> StringSchema(description = description)
      }
    if (!descriptor.isElementOptional(index) && !element.isNullable) required += name
  }
  return RequestedSchema(properties = properties, required = required.ifEmpty { null })
}
