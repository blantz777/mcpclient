package com.lantz.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Framework class for connecting to a single external MCP server and exposing
 * its tools as {@link ToolDefinition} instances.
 *
 * <p>This class is <strong>not</strong> a Spring bean — it is created and managed
 * by {@link ExternalMcpRegistry}, which auto-discovers servers and handles lifecycle.</p>
 *
 * <h2>Transport support</h2>
 * <ul>
 *   <li><strong>Stdio</strong> — the server runs as a subprocess communicating over
 *       stdin/stdout. Use {@link #forStdio(String, List, Duration, String)} to create
 *       an instance.</li>
 *   <li><strong>HTTP (future)</strong> — the server is a running HTTP service. Use
 *       {@link #forHttp(String, String, Duration)} when an HTTP transport is needed.</li>
 * </ul>
 *
 * <h2>Tool discovery</h2>
 * {@link #buildToolDefinitions()} calls {@code listTools()} on the connected server and
 * converts each {@link ToolSpecification} to a {@link ToolDefinition}:
 * <ul>
 *   <li>Name and description come directly from the server's tool spec.</li>
 *   <li>Parameters are extracted from {@link ToolSpecification#parameters()} properties.</li>
 *   <li>The {@code hasTool} predicate is auto-derived from significant words in the tool
 *       name (e.g. {@code get_weather_forecast} → prompts containing "weather" or
 *       "forecast" trigger the tool).</li>
 * </ul>
 *
 * <h2>Lifecycle</h2>
 * Instances are created by the static factories. Callers must invoke {@link #close()} when
 * done (managed automatically by {@link ExternalMcpRegistry} via {@code @PreDestroy}).
 */
public class McpClientSupport implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpClientSupport.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Common short words excluded from auto-generated {@code hasTool} predicates.
     * These appear in many tool names but carry no discriminating intent signal.
     */
    private static final Set<String> SKIP_WORDS = Set.of(
            "get", "set", "list", "fetch", "a", "an", "the", "by",
            "in", "to", "from", "for", "of", "on", "at", "up");

    private final String    name;
    private final McpClient client;
    private final boolean   available;

    // ── Private constructor — use static factories ────────────────────────────

    private McpClientSupport(String name, McpClient client, boolean available) {
        this.name      = name;
        this.client    = client;
        this.available = available;
    }

    // ── Static factories ──────────────────────────────────────────────────────

    /**
     * Creates a support instance backed by a <strong>stdio transport</strong>.
     *
     * <p>The {@code command} list is passed directly to {@link StdioMcpTransport}; the
     * process is started immediately. A {@code listTools()} call verifies the connection
     * before the instance is returned. If anything fails, an instance with
     * {@link #isAvailable()} returning {@code false} is returned rather than throwing.</p>
     *
     * @param name          display name used in log messages (typically the JAR basename)
     * @param command       the command to launch, e.g. {@code ["java", "-jar", "/tmp/server.jar"]}
     * @param timeout       per-tool-call execution timeout
     * @param clientVersion version string reported to the server during the MCP handshake
     * @return a configured {@code McpClientSupport}; never {@code null}
     */
    public static McpClientSupport forStdio(String name, List<String> command,
                                            Duration timeout, String clientVersion) {
        try {
            McpTransport transport = new StdioMcpTransport.Builder()
                    .command(command)
                    .logEvents(false)
                    .build();

            McpClient client = new DefaultMcpClient.Builder()
                    .transport(transport)
                    .clientName("mcpclient")
                    .clientVersion(clientVersion)
                    .toolExecutionTimeout(timeout)
                    .build();

            var tools = client.listTools();
            log.info("McpClientSupport[{}]: connected via stdio, tools={}",
                    name, tools.stream().map(ToolSpecification::name).toList());

            return new McpClientSupport(name, client, true);

        } catch (Exception e) {
            log.warn("McpClientSupport[{}]: stdio connection failed — {}", name, e.getMessage());
            return new McpClientSupport(name, null, false);
        }
    }

    /**
     * Creates a support instance backed by an <strong>HTTP/SSE transport</strong>.
     *
     * <p>Currently a stub — returns an unavailable instance. Implement using
     * {@code HttpMcpTransport} from {@code langchain4j-mcp} when needed:</p>
     * <pre>
     * HttpMcpTransport transport = new HttpMcpTransport.Builder()
     *         .sseUrl(baseUrl + "/mcp/sse")
     *         .postUrl(baseUrl + "/mcp")
     *         .build();
     * </pre>
     *
     * @param name    display name for log messages
     * @param baseUrl base URL of the MCP HTTP server, e.g. {@code "http://host:8090"}
     * @param timeout per-tool-call execution timeout
     * @return a configured {@code McpClientSupport}; never {@code null}
     */
    public static McpClientSupport forHttp(String name, String baseUrl, Duration timeout) {
        // TODO: implement when HTTP MCP servers are needed.
        log.warn("McpClientSupport[{}]: HTTP transport not yet implemented", name);
        return new McpClientSupport(name, null, false);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Returns the display name of this client (typically the JAR filename without extension).
     *
     * @return display name; never {@code null}
     */
    public String name() { return name; }

    /**
     * Returns {@code true} if the connection to the external server was established
     * successfully and tool calls can be made.
     *
     * @return {@code true} when operational
     */
    public boolean isAvailable() { return available; }

    /**
     * Fetches the tool list from the connected server and converts each
     * {@link ToolSpecification} to a {@link ToolDefinition}.
     *
     * <p>The {@code hasTool} predicate for each tool is auto-generated from significant
     * words in the tool name. The executor delegates back to
     * {@link #executeAsContent(String, JsonNode)}.</p>
     *
     * @return list of {@link ToolDefinition} instances; empty if the client is unavailable
     */
    public List<ToolDefinition> buildToolDefinitions() {
        if (!available || client == null) return List.of();

        List<ToolDefinition> result = new ArrayList<>();
        try {
            for (ToolSpecification spec : client.listTools()) {
                result.add(toToolDefinition(spec));
                log.debug("McpClientSupport[{}]: registered tool '{}'", name, spec.name());
            }
        } catch (Exception e) {
            log.warn("McpClientSupport[{}]: failed to list tools — {}", name, e.getMessage());
        }
        return List.copyOf(result);
    }

    /**
     * Executes the named tool on the external server and wraps the result as an
     * MCP content-block {@link ArrayNode}.
     *
     * <p>If the client is unavailable or if the call fails, an error text block is
     * returned rather than throwing, allowing callers to return a graceful response.</p>
     *
     * @param toolName  the MCP tool name to call
     * @param arguments the tool arguments as a {@link JsonNode} object
     * @return MCP content-block array with the tool result or an error message
     */
    public ArrayNode executeAsContent(String toolName, JsonNode arguments) {
        JsonNodeFactory f = JsonNodeFactory.instance;
        if (!available || client == null) {
            return f.arrayNode().add(f.objectNode().put("type", "text")
                    .put("text", name + " is unavailable."));
        }
        try {
            String argsJson = MAPPER.writeValueAsString(arguments);
            log.info("McpClientSupport[{}]: calling tool='{}' args={}", name, toolName, argsJson);

            String result = client.executeTool(ToolExecutionRequest.builder()
                    .id(UUID.randomUUID().toString())
                    .name(toolName)
                    .arguments(argsJson)
                    .build());

            log.info("McpClientSupport[{}]: tool='{}' returned {} chars",
                    name, toolName, result != null ? result.length() : 0);

            return f.arrayNode().add(f.objectNode().put("type", "text")
                    .put("text", result != null ? result : ""));

        } catch (Exception e) {
            log.error("McpClientSupport[{}]: tool '{}' failed: {}", name, toolName, e.getMessage(), e);
            return f.arrayNode().add(f.objectNode().put("type", "text")
                    .put("text", "Tool execution failed: " + e.getMessage()));
        }
    }

    /**
     * Performs a live health check by calling {@code listTools()} on the server.
     *
     * <p>For stdio servers the JSON-RPC round-trip is typically a few milliseconds.
     * If the subprocess has died, the transport throws quickly (broken-pipe / EOF).
     * This method is blocking; callers should wrap it in a {@code CompletableFuture}
     * with an {@code orTimeout} to bound the probe window.</p>
     *
     * @return {@code "up [tool1, tool2, ...]"} on success, or {@code "down"} on any failure
     */
    public String liveStatus() {
        if (client == null) return "down";
        try {
            List<ToolSpecification> tools = client.listTools();
            String names = tools.stream()
                    .map(ToolSpecification::name)
                    .collect(java.util.stream.Collectors.joining(", "));
            return "up [" + names + "]";
        } catch (Exception e) {
            log.debug("McpClientSupport[{}]: live check failed — {}", name, e.getMessage());
            return "down";
        }
    }

    /**
     * Closes the MCP client and terminates the subprocess (if stdio transport).
     */
    @Override
    public void close() {
        if (client != null) {
            try {
                client.close();
                log.info("McpClientSupport[{}]: closed", name);
            } catch (Exception e) {
                log.warn("McpClientSupport[{}]: error closing — {}", name, e.getMessage());
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Extracts a JAR resource from the classpath to a temporary file so it can be
     * launched as a subprocess. Resources embedded in a fat-JAR cannot be exec'd directly.
     *
     * @param resourcePath classpath-relative path, e.g. {@code "/mcp/server.jar"}
     * @return path of the extracted temp file
     * @throws IOException if the resource is missing or cannot be written
     */
    public static Path extractJar(String resourcePath) throws IOException {
        try (InputStream in = McpClientSupport.class.getResourceAsStream(resourcePath)) {
            if (in == null) throw new IOException("Classpath resource not found: " + resourcePath);
            Path dest = Files.createTempFile("mcp-", ".jar");
            dest.toFile().deleteOnExit();
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
            return dest;
        }
    }

    // ── ToolDefinition construction ───────────────────────────────────────────

    private ToolDefinition toToolDefinition(ToolSpecification spec) {
        List<ToolParameter> params   = extractParameters(spec);
        Predicate<String>   pred     = predicateFromName(spec.name());
        String              desc     = spec.description() != null ? spec.description() : spec.name();
        String              toolName = spec.name();

        return ToolDefinition.of(
                toolName,
                desc,
                params,
                pred,
                (args, key) -> executeAsContent(toolName, args)
        );
    }

    /**
     * Extracts {@link ToolParameter} instances from a {@link ToolSpecification}.
     *
     * <p>Uses {@link ToolSpecification#parameters()} which returns a
     * {@link JsonObjectSchema}. Each entry in {@code properties()} is a
     * {@link JsonSchemaElement} subtype; the description is read via a pattern switch
     * since {@code JsonSchemaElement} itself does not declare a {@code description()}
     * method.</p>
     *
     * @param spec the tool specification from the remote server
     * @return an unmodifiable list of parameters; empty if the spec has no schema
     */
    private static List<ToolParameter> extractParameters(ToolSpecification spec) {
        JsonObjectSchema schema = spec.parameters();
        if (schema == null || schema.properties() == null) {
            return List.of();
        }
        List<ToolParameter> result = new ArrayList<>();
        for (Map.Entry<String, JsonSchemaElement> entry : schema.properties().entrySet()) {
            String name = entry.getKey();
            String desc = descriptionOf(entry.getValue());
            result.add(new ToolParameter(name, desc != null ? desc : ""));
        }
        return List.copyOf(result);
    }

    /**
     * Extracts the {@code description} from any {@link JsonSchemaElement} subtype.
     * Every known concrete type exposes {@code description()}, but the interface itself
     * does not declare the method, so a pattern switch is required.
     *
     * @param element a schema element from {@link JsonObjectSchema#properties()}
     * @return the description string, or {@code null} if the type is unrecognized
     */
    private static String descriptionOf(JsonSchemaElement element) {
        return switch (element) {
            case JsonStringSchema  s -> s.description();
            case JsonNumberSchema  s -> s.description();
            case JsonIntegerSchema s -> s.description();
            case JsonBooleanSchema s -> s.description();
            case JsonArraySchema   s -> s.description();
            case JsonEnumSchema    s -> s.description();
            case JsonObjectSchema  s -> s.description();
            default                 -> null;
        };
    }

    /**
     * Derives a {@code hasTool} predicate from significant words in the tool name.
     *
     * <p>The tool name is split on {@code _}, common short words are filtered out,
     * and a predicate is built that returns {@code true} if the prompt contains
     * any of the remaining words. For example, {@code get_weather_forecast} produces
     * a predicate matching prompts containing "weather" or "forecast".</p>
     *
     * <p>If no significant words remain after filtering, the predicate always returns
     * {@code false}.</p>
     *
     * @param toolName the MCP tool name, e.g. {@code "get_weather_forecast"}
     * @return a prompt-matching predicate; never {@code null}
     */
    static Predicate<String> predicateFromName(String toolName) {
        List<String> keywords = Arrays.stream(toolName.toLowerCase().split("_"))
                .filter(w -> w.length() > 2 && !SKIP_WORDS.contains(w))
                .distinct()
                .toList();

        if (keywords.isEmpty()) return prompt -> false;

        return prompt -> {
            if (prompt == null || prompt.isBlank()) return false;
            String lower = prompt.toLowerCase();
            return keywords.stream().anyMatch(lower::contains);
        };
    }
}
