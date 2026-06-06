package com.lantz.mcpserver.pojo;

import com.lantz.mcpserver.ToolExecutor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Self-contained definition of a single MCP tool.
 *
 * <p>A value class carrying everything needed for tool routing and execution:</p>
 * <ul>
 *   <li>{@link #name()} — MCP tool identifier, e.g. {@code "get_weather_forecast"}</li>
 *   <li>{@link #description()} — LLM-readable description of when to call this tool</li>
 *   <li>{@link #parameters()} — ordered list of {@link ToolParameter} instances</li>
 *   <li>{@link #hasTool(String)} — prompt-detection predicate</li>
 *   <li>{@link #executeTool(JsonNode, String)} — tool implementation via {@link ToolExecutor}</li>
 * </ul>
 *
 * <p>Use the static {@link #of} factory for concise construction:</p>
 * <pre>
 * ToolDefinition.of(
 *     "get_weather_forecast",
 *     "Use this when the user asks for a weather forecast.",
 *     List.of(new ToolParameter("location", "City or region name.")),
 *     prompt -&gt; prompt.toLowerCase().contains("weather"),
 *     (args, key) -&gt; fetchWeatherContent(args)
 * )
 * </pre>
 */
public final class ToolDefinition {

    private final String              name;
    private final String              description;
    private final List<ToolParameter> parameters;
    private final Predicate<String>   matcher;
    private final ToolExecutor        executor;

    /**
     * Creates a fully configured tool definition.
     *
     * @param name        the MCP tool identifier; must not be {@code null}
     * @param description human-readable description shown to the LLM in {@code tools/list};
     *                    must not be {@code null}
     * @param parameters  ordered list of {@link ToolParameter} instances; pass an empty list
     *                    if the tool takes no arguments
     * @param matcher     predicate that returns {@code true} when a natural-language prompt
     *                    warrants calling this tool
     * @param executor    implementation that performs the tool's work; must not be {@code null}
     */
    public ToolDefinition(String name,
                          String description,
                          List<ToolParameter> parameters,
                          Predicate<String> matcher,
                          ToolExecutor executor) {
        this.name        = Objects.requireNonNull(name,        "name");
        this.description = Objects.requireNonNull(description, "description");
        this.parameters  = List.copyOf(parameters);
        this.matcher     = Objects.requireNonNull(matcher,     "matcher");
        this.executor    = Objects.requireNonNull(executor,    "executor");
    }

    // ── Accessors ─────────────────────────────────────────────────────────────

    /**
     * Returns the MCP tool name — used in {@code tools/list} and {@code tools/call}.
     *
     * @return the tool name; never {@code null}
     */
    public String name() { return name; }

    /**
     * Returns the LLM-readable description of when and why to call this tool.
     *
     * @return the tool description; never {@code null}
     */
    public String description() { return description; }

    /**
     * Returns the ordered list of input parameters used to build the MCP {@code inputSchema}.
     *
     * @return an unmodifiable list; may be empty if the tool takes no arguments
     */
    public List<ToolParameter> parameters() { return parameters; }

    // ── Runtime ───────────────────────────────────────────────────────────────

    /**
     * Returns {@code true} if the prompt warrants invoking this tool.
     *
     * @param prompt the natural-language prompt to test
     * @return {@code true} if the tool's predicate matches the prompt
     */
    public boolean hasTool(String prompt) { return matcher.test(prompt); }

    /**
     * Executes the tool with the supplied arguments and returns MCP content blocks.
     *
     * @param arguments JSON object of tool arguments from the MCP {@code tools/call} request
     * @param memoryKey session key for sub-agent chat-memory continuity
     * @return          MCP content-block array (e.g. {@code [{"type":"text","text":"..."}]})
     * @throws Exception if the executor fails
     */
    public ArrayNode executeTool(JsonNode arguments, String memoryKey) throws Exception {
        return executor.execute(arguments, memoryKey);
    }

    // ── Factory ───────────────────────────────────────────────────────────────

    /**
     * Convenience factory equivalent to calling the constructor — reads more
     * naturally in a {@code List.of()} initialiser.
     *
     * @param name        the MCP tool identifier; must not be {@code null}
     * @param description description shown to the LLM in {@code tools/list}; must not be {@code null}
     * @param parameters  list of {@link ToolParameter} instances for the {@code inputSchema}
     * @param matcher     predicate deciding whether a prompt should invoke this tool
     * @param executor    implementation that performs the tool's work
     * @return            a new {@code ToolDefinition} with the given components
     */
    public static ToolDefinition of(String name,
                                    String description,
                                    List<ToolParameter> parameters,
                                    Predicate<String> matcher,
                                    ToolExecutor executor) {
        return new ToolDefinition(name, description, parameters, matcher, executor);
    }
}
