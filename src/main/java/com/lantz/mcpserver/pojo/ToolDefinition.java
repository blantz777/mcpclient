package com.lantz.mcpserver.pojo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.lantz.mcpserver.ToolExecutor;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Self-contained definition of a single MCP tool.
 *
 * <p>A value class carrying everything needed for tool routing and execution:
 *
 * <ul>
 *   <li>{@link #name()} — MCP tool identifier, e.g. {@code "get_weather_forecast"}
 *   <li>{@link #description()} — LLM-readable description of when to call this tool
 *   <li>{@link #parameters()} — ordered list of {@link ToolParameter} instances
 *   <li>{@link #hasTool(String)} — prompt-detection predicate
 *   <li>{@link #executeTool(JsonNode, String)} — tool implementation via {@link ToolExecutor}
 * </ul>
 *
 * <p>Use the static {@link #of} factory for concise construction:
 *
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
public class ToolDefinition {

  private final String name;
  private final String description;
  private final List<ToolParameter> parameters;
  private final Predicate<String> matcher;
  private final ToolExecutor executor;
  private final String source;

  /**
   * Creates a fully configured tool definition with an explicit source identifier.
   *
   * @param name the MCP tool identifier; must not be {@code null}
   * @param description human-readable description shown to the LLM in {@code tools/list}; must not
   *     be {@code null}
   * @param parameters ordered list of {@link ToolParameter} instances; pass an empty list if the
   *     tool takes no arguments
   * @param matcher predicate that returns {@code true} when a natural-language prompt warrants
   *     calling this tool
   * @param executor implementation that performs the tool's work; must not be {@code null}
   * @param source identifier of the MCP server or system that owns this tool; never {@code null}
   */
  public ToolDefinition(
      final String name,
      final String description,
      final List<ToolParameter> parameters,
      final Predicate<String> matcher,
      final ToolExecutor executor,
      final String source) {
    this.name = Objects.requireNonNull(name, "name");
    this.description = Objects.requireNonNull(description, "description");
    this.parameters = List.copyOf(parameters);
    this.matcher = Objects.requireNonNull(matcher, "matcher");
    this.executor = Objects.requireNonNull(executor, "executor");
    this.source = Objects.requireNonNull(source, "source");
  }

  /**
   * Creates a tool definition with {@code source} defaulting to {@code "internal"}.
   *
   * @param name the MCP tool identifier; must not be {@code null}
   * @param description human-readable description shown to the LLM in {@code tools/list}; must not
   *     be {@code null}
   * @param parameters ordered list of {@link ToolParameter} instances; pass an empty list if the
   *     tool takes no arguments
   * @param matcher predicate that returns {@code true} when a natural-language prompt warrants
   *     calling this tool
   * @param executor implementation that performs the tool's work; must not be {@code null}
   */
  public ToolDefinition(
      final String name,
      final String description,
      final List<ToolParameter> parameters,
      final Predicate<String> matcher,
      final ToolExecutor executor) {
    this(name, description, parameters, matcher, executor, "internal");
  }

  // ── Accessors ─────────────────────────────────────────────────────────────

  /**
   * Returns the MCP tool name — used in {@code tools/list} and {@code tools/call}.
   *
   * @return the tool name; never {@code null}
   */
  public String name() {
    return name;
  }

  /**
   * Returns the LLM-readable description of when and why to call this tool.
   *
   * @return the tool description; never {@code null}
   */
  public String description() {
    return description;
  }

  /**
   * Returns the ordered list of input parameters used to build the MCP {@code inputSchema}.
   *
   * @return an unmodifiable list; may be empty if the tool takes no arguments
   */
  public List<ToolParameter> parameters() {
    return parameters;
  }

  /**
   * Returns {@code true} if the tool result should be narrated by an LLM before being returned to
   * the client. Returns {@code false} if the result should be passed through verbatim.
   *
   * <p>The base implementation always returns {@code false}. Subclasses may override this to carry
   * an application-specific narration flag (e.g. {@code ClusterToolDefinition}).
   *
   * @return whether narration is needed
   */
  public boolean needsNarration() {
    return false;
  }

  // ── Protected accessors for subclasses ───────────────────────────────────

  /**
   * Returns the prompt-matching predicate. Exposed for subclasses and utilities that need to
   * copy-construct (e.g. when implementing a {@code withXxx} copy-with-change pattern).
   *
   * @return the prompt-matching predicate
   */
  public Predicate<String> matcher() {
    return matcher;
  }

  /**
   * Returns the tool executor. Exposed for subclasses and utilities that need to copy-construct.
   *
   * @return the tool executor
   */
  public ToolExecutor executor() {
    return executor;
  }

  /**
   * Returns the identifier of the MCP server or system that owns this tool (e.g. the server name
   * passed to {@code McpClientSupport.forStdio} / {@code forHttp}, or {@code "internal"} for tools
   * defined directly by the application).
   *
   * @return the source identifier; never {@code null}
   */
  public String source() {
    return source;
  }

  // ── Runtime ───────────────────────────────────────────────────────────────

  /**
   * Returns {@code true} if the prompt warrants invoking this tool.
   *
   * @param prompt the natural-language prompt to test
   * @return {@code true} if the tool's predicate matches the prompt
   */
  public boolean hasTool(final String prompt) {
    return matcher.test(prompt);
  }

  /**
   * Executes the tool with the supplied arguments and returns MCP content blocks.
   *
   * @param arguments JSON object of tool arguments from the MCP {@code tools/call} request
   * @param memoryKey session key for sub-agent chat-memory continuity
   * @return MCP content-block array (e.g. {@code [{"type":"text","text":"..."}]})
   * @throws Exception if the executor fails
   */
  public ArrayNode executeTool(final JsonNode arguments, final String memoryKey) throws Exception {
    return executor.execute(arguments, memoryKey);
  }

  // ── Factory ───────────────────────────────────────────────────────────────

  /**
   * Convenience factory equivalent to calling the constructor — reads more naturally in a {@code
   * List.of()} initialiser.
   *
   * @param name the MCP tool identifier; must not be {@code null}
   * @param description description shown to the LLM in {@code tools/list}; must not be {@code null}
   * @param parameters list of {@link ToolParameter} instances for the {@code inputSchema}
   * @param matcher predicate deciding whether a prompt should invoke this tool
   * @param executor implementation that performs the tool's work
   * @return a new {@code ToolDefinition} with the given components
   */
  public static ToolDefinition of(
      final String name,
      final String description,
      final List<ToolParameter> parameters,
      final Predicate<String> matcher,
      final ToolExecutor executor) {
    return new ToolDefinition(name, description, parameters, matcher, executor);
  }

  /**
   * Convenience factory that includes an explicit {@code source} identifier.
   *
   * @param name the MCP tool identifier; must not be {@code null}
   * @param description description shown to the LLM in {@code tools/list}; must not be {@code null}
   * @param parameters list of {@link ToolParameter} instances for the {@code inputSchema}
   * @param matcher predicate deciding whether a prompt should invoke this tool
   * @param executor implementation that performs the tool's work
   * @param source identifier of the MCP server or system that owns this tool
   * @return a new {@code ToolDefinition} with the given components
   */
  public static ToolDefinition of(
      final String name,
      final String description,
      final List<ToolParameter> parameters,
      final Predicate<String> matcher,
      final ToolExecutor executor,
      final String source) {
    return new ToolDefinition(name, description, parameters, matcher, executor, source);
  }
}
