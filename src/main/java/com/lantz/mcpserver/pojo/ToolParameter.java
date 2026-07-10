package com.lantz.mcpserver.pojo;

/**
 * Describes a single input parameter of a {@link ToolDefinition}.
 *
 * <p>Maps directly to one entry in the MCP {@code inputSchema.properties} object, with {@code
 * optional} controlling whether the name is also added to {@code inputSchema.required}:
 *
 * <pre>
 * "properties": {
 *   "prompt": { "type": "string", "description": "Detailed image description." }
 * },
 * "required": ["prompt"]
 * </pre>
 *
 * @param name the parameter name as it appears in the MCP {@code inputSchema} and in the {@code
 *     arguments} JSON sent by {@code tools/call}
 * @param description human-readable description shown to the LLM so it knows what value to supply;
 *     may be {@code null} or blank to omit the field
 * @param optional {@code true} if the model/client may omit this argument; {@code false} (the
 *     default via the two-argument constructor) if it must always be supplied. Only affects what is
 *     advertised in the tool's schema — it does not change how the executor reads {@code args}; an
 *     executor for an optional parameter must itself supply a fallback when the value is absent
 *     (e.g. {@code args.path(name).asText("default")}) rather than treating absence as an error.
 */
public record ToolParameter(String name, String description, boolean optional) {

  /**
   * Convenience constructor for a required parameter — equivalent to {@code new ToolParameter(name,
   * description, false)}.
   *
   * @param name the parameter name
   * @param description human-readable description shown to the LLM
   */
  public ToolParameter(final String name, final String description) {
    this(name, description, false);
  }
}
