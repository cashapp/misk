package misk.mcp.internal

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import kotlinx.serialization.SerializationException
import misk.mcp.McpJson
import misk.mcp.protocol.JSONRPCMessage

/**
 * Lets misk's JSON unmarshaller decode the [JSONRPCMessage] request body of an MCP action, with [McpJson]. A Moshi
 * adapter, rather than an unmarshaller of its own, works whatever order the web and MCP modules are installed in.
 */
internal object McpJsonRpcMessageAdapter : JsonAdapter<JSONRPCMessage>() {
  /** Throws [JsonDataException], which misk answers with 400, for a body that isn't one JSON-RPC message. */
  override fun fromJson(reader: JsonReader): JSONRPCMessage =
    try {
      reader.nextSource().use { McpJson.decodeFromString(JSONRPCMessage.serializer(), it.readUtf8()) }
    } catch (e: JsonEncodingException) {
      throw JsonDataException("Not a JSON-RPC message: ${e.message}", e)
    } catch (e: SerializationException) {
      throw JsonDataException("Not a JSON-RPC message: ${e.message}", e)
    } catch (e: IllegalArgumentException) {
      throw JsonDataException("Not a JSON-RPC message: ${e.message}", e)
    }

  override fun toJson(writer: JsonWriter, value: JSONRPCMessage?) {
    if (value == null) {
      writer.nullValue()
    } else {
      writer.valueSink().use { it.writeUtf8(McpJson.encodeToString(JSONRPCMessage.serializer(), value)) }
    }
  }
}
