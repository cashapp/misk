@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import com.networknt.schema.InputFormat
import com.networknt.schema.Schema
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import misk.annotation.ExperimentalMiskApi
import org.junit.jupiter.api.Test

/** The schema a client is shown for a tool whose arguments or result hold arbitrary JSON. */
class McpToolJsonArgumentSchemaTest {

  @Serializable
  data class SignalInput(
    val name: String,
    @Description("The signal's input: any JSON value") val input: JsonElement? = null,
  )

  @Serializable data class TextInput(val text: String)

  @Serializable data class JsonOutput(val result: JsonElement)

  private class SignalTool : McpTool<SignalInput>() {
    override val name = "signal"
    override val description = "Sends a signal with any JSON input"

    override suspend fun handle(input: SignalInput): ToolResult = ToolResult(TextContent(input.name))
  }

  private class TextTool : McpTool<TextInput>() {
    override val name = "text"
    override val description = "Takes no JSON-typed argument"

    override suspend fun handle(input: TextInput): ToolResult = ToolResult(TextContent(input.text))
  }

  private class JsonResultTool : StructuredMcpTool<TextInput, JsonOutput>() {
    override val name = "json_result"
    override val description = "Returns arbitrary JSON"

    override suspend fun handle(input: TextInput): ToolResult = ToolResult(JsonOutput(result = JsonObject(emptyMap())))
  }

  @Test
  fun `a nullable JSON argument accepts every JSON value and may be left out`() {
    val schema = validator(SignalTool().inputSchema)

    val inputs =
      listOf(
        """{"name":"s"}""",
        """{"name":"s","input":null}""",
        """{"name":"s","input":"text"}""",
        """{"name":"s","input":42}""",
        """{"name":"s","input":true}""",
        """{"name":"s","input":[1,"two",{"three":3}]}""",
        """{"name":"s","input":{"nested":{"list":[1,2,3]}}}""",
      )
    inputs.forEach { input -> assertEquals(emptyList(), schema.validate(input, InputFormat.JSON), input) }
  }

  @Test
  fun `a JSON argument's schema still refuses what the other arguments do not allow`() {
    val schema = validator(SignalTool().inputSchema)

    assertTrue(schema.validate("""{"input":{"a":1}}""", InputFormat.JSON).isNotEmpty())
    assertTrue(schema.validate("""{"name":7,"input":{"a":1}}""", InputFormat.JSON).isNotEmpty())
  }

  @Test
  fun `the input schema carries the definitions its properties refer to`() {
    val defs = SignalTool().inputSchema.defs

    assertEquals(setOf("JsonPrimitive", "JsonArray", "JsonObject", "JsonElement"), defs?.keys)
  }

  @Test
  fun `the output schema carries the definitions its properties refer to`() {
    val outputSchema = JsonResultTool().outputSchema

    assertEquals(setOf("JsonPrimitive", "JsonArray", "JsonObject", "JsonElement"), outputSchema.defs?.keys)
    assertEquals(emptyList(), validator(outputSchema).validate("""{"result":{"a":[1,2]}}""", InputFormat.JSON))
  }

  @Test
  fun `a tool without JSON-typed arguments has no definitions in its schema`() {
    assertNull(TextTool().inputSchema.defs)
  }

  private fun validator(toolSchema: ToolSchema): Schema =
    SCHEMA_REGISTRY.getSchema(McpJson.encodeToString(ToolSchema.serializer(), toolSchema))

  companion object {
    private val SCHEMA_REGISTRY =
      SchemaRegistry.builder().defaultDialectId(SpecificationVersion.DRAFT_2020_12.dialectId).build()
  }
}
