package com.lantz.mcpserver.pojo;

/**
 * Describes a single input parameter of a {@link ToolDefinition}.
 *
 * <p>Maps directly to one entry in the MCP {@code inputSchema.properties} object:</p>
 * <pre>
 * "properties": {
 *   "prompt": { "type": "string", "description": "Detailed image description." }
 * }
 * </pre>
 *
 * @param name        the parameter name as it appears in the MCP {@code inputSchema}
 *                    and in the {@code arguments} JSON sent by {@code tools/call}
 * @param description human-readable description shown to the LLM so it knows what
 *                    value to supply; may be {@code null} or blank to omit the field
 */
public record ToolParameter(String name, String description) {}
