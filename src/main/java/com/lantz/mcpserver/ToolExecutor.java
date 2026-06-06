package com.lantz.mcpserver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.lantz.mcpserver.pojo.ToolDefinition;

/**
 * Executes a {@link ToolDefinition} and returns MCP content blocks.
 *
 * <p>Equivalent to {@code BiFunction<JsonNode, String, ArrayNode>} but declares
 * {@code throws Exception} so implementations can propagate checked exceptions
 * without wrapping.</p>
 *
 * <p>Typical usage as a lambda in {@link ToolDefinition#of}:</p>
 * <pre>
 * (args, memoryKey) -&gt; {
 *     String input = args.path("param").asText();
 *     // ... business logic ...
 *     JsonNodeFactory f = JsonNodeFactory.instance;
 *     return f.arrayNode().add(
 *         f.objectNode().put("type", "text").put("text", "Result: " + input));
 * }
 * </pre>
 */
@FunctionalInterface
public interface ToolExecutor {

    /**
     * Executes the tool with the supplied arguments and returns MCP content blocks.
     *
     * @param arguments JSON object of tool arguments from the MCP {@code tools/call} request
     * @param memoryKey session key for sub-agent chat-memory continuity
     * @return          MCP content-block array containing one or more content objects
     *                  (e.g. {@code [{"type":"text","text":"..."}]})
     * @throws Exception if the tool fails; the transport layer will convert this to
     *                   a tool-result response with {@code isError: true}
     */
    ArrayNode execute(JsonNode arguments, String memoryKey) throws Exception;
}
