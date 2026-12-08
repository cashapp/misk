package misk.mcp

import kotlinx.serialization.json.JsonObject
import misk.annotation.ExperimentalMiskApi
import misk.mcp.protocol.Icon
import misk.mcp.protocol.ReadResourceRequest
import misk.mcp.protocol.ResourceResponse

/**
 * Abstraction for a resource template in the Model Context Protocol (MCP) specification.
 *
 * Resource templates are parameterized resources that use RFC 6570 URI templates (e.g.,
 * `schema://database/{tableName}`) to match multiple URIs dynamically. When a client reads a URI matching the template,
 * the server extracts the variable values and passes them to the handler.
 *
 * ## Implementation Requirements
 *
 * Implementations must:
 * - Provide a [uriTemplate] using RFC 6570 `{variableName}` or `{+variableName}` expressions
 * - Include a human-readable [name] for the resource template
 * - Include a [description] explaining what resources this template serves
 * - Optionally specify a [mimeType] (defaults to "text/html")
 * - Implement the [handler] function to return content based on the request and extracted variables
 *
 * ## Registration
 *
 * Resource templates should be registered with an MCP server using [McpResourceTemplateModule]:
 * ```kotlin
 * // In your Guice module configuration
 * install(McpResourceTemplateModule.create<MyResourceTemplate>())
 * ```
 *
 * ## Example Implementation
 *
 * ```kotlin
 * @Singleton
 * class TableSchemaResource @Inject constructor(
 *   private val schemaService: SchemaService
 * ) : McpResourceTemplate {
 *   override val uriTemplate = "schema://database/{tableName}"
 *   override val name = "Database Table Schema"
 *   override val description = "Schema for any database table"
 *   override val mimeType = "application/json"
 *
 *   override suspend fun handler(
 *     request: ReadResourceRequest,
 *     variables: Map<String, String>,
 *   ): ReadResourceResult {
 *     val tableName = variables["tableName"]!!
 *     val schema = schemaService.getTableSchema(tableName)
 *     return ReadResourceResult(
 *       contents = listOf(TextResourceContents(schema.toJson(), request.uri))
 *     )
 *   }
 * }
 * ```
 *
 * ## URI Template Syntax
 *
 * Simple `{variableName}` expressions match a single URI path segment, and reserved `{+variableName}` expressions match
 * the rest of the URI, slashes included. Other operator expressions (`{#var}`, `{?var}`, etc.) are treated as literals.
 *
 * Examples:
 * - `schema://database/{tableName}` - matches `schema://database/users`
 * - `docs://api/{version}/{endpoint}` - matches `docs://api/v2/users`
 * - `logs://service/{serviceName}/date/{date}` - matches `logs://service/auth/date/2025-01-01`
 *
 * @see McpResourceTemplateModule for registration and dependency injection
 * @see McpResource for static (non-parameterized) resources
 * @see <a href="https://modelcontextprotocol.io/specification/2025-06-18">MCP Specification</a>
 */
@ExperimentalMiskApi
interface McpResourceTemplate {
  /**
   * RFC 6570 URI template for this resource.
   *
   * `{variableName}` matches a single URI path segment and `{+variableName}` matches the rest of the URI.
   */
  val uriTemplate: String

  /**
   * Human-readable name for this resource template.
   *
   * Exposed to clients and AI models to help them understand what resources this template serves.
   */
  val name: String

  /**
   * Human-readable description of this resource template's purpose.
   *
   * Should explain what family of resources this template provides access to and what the URI template variables
   * represent.
   */
  val description: String

  /** Human-readable display name. Clients fall back to [name] when it's null. */
  val title: String?
    get() = null

  /** Icons a client may show for this resource template. */
  val icons: List<Icon>
    get() = emptyList()

  /** The `_meta` of this resource template's entry in `resources/templates/list`. */
  val meta: JsonObject?
    get() = null

  /**
   * MIME type indicating the format of the resource content.
   *
   * Defaults to "text/html" but should be overridden to match the actual content type being returned.
   */
  val mimeType: String
    get() = "text/html"

  /**
   * Handles incoming resource read requests matched by this template.
   *
   * @param request The incoming resource read request containing the resolved URI
   * @param variables Map of extracted URI template variable names to their matched values. For example, template
   *   `schema://database/{tableName}` matched against `schema://database/users` produces `mapOf("tableName" to
   *   "users")`.
   * @return The resource content with appropriate MIME type and encoding, or [misk.mcp.inputRequired]'s result to ask
   *   the client for more input
   * @throws misk.mcp.protocol.McpException to end the request with that JSON-RPC error. Any other exception ends it
   *   with `-32603`.
   */
  suspend fun handler(request: ReadResourceRequest, variables: Map<String, String>): ResourceResponse
}
