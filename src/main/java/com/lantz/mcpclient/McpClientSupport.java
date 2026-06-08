package com.lantz.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Framework class for connecting to a single external MCP server and exposing its tools as {@link
 * ToolDefinition} instances.
 *
 * <p>This class is <strong>not</strong> a Spring bean — it is created and managed by {@link
 * ExternalMcpRegistry}, which auto-discovers servers and handles lifecycle.
 *
 * <h2>Transport support</h2>
 *
 * <ul>
 *   <li><strong>Stdio</strong> — the server runs as a subprocess communicating over stdin/stdout.
 *       Use {@link #forStdio(String, List, Duration, String)} to create an instance.
 *   <li><strong>HTTP (future)</strong> — the server is a running HTTP service. Use {@link
 *       #forHttp(String, String, Duration)} when an HTTP transport is needed.
 * </ul>
 *
 * <h2>Tool discovery</h2>
 *
 * {@link #buildToolDefinitions()} calls {@code listTools()} on the connected server and converts
 * each {@link ToolSpecification} to a {@link ToolDefinition}:
 *
 * <ul>
 *   <li>Name and description come directly from the server's tool spec.
 *   <li>Parameters are extracted from {@link ToolSpecification#parameters()} properties.
 *   <li>The {@code hasTool} predicate is auto-derived from significant words in the tool name (e.g.
 *       {@code get_weather_forecast} → prompts containing "weather" or "forecast" trigger the
 *       tool).
 * </ul>
 *
 * <h2>Lifecycle</h2>
 *
 * Instances are created by the static factories. Callers must invoke {@link #close()} when done
 * (managed automatically by {@link ExternalMcpRegistry} via {@code @PreDestroy}).
 */
public final class McpClientSupport implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(McpClientSupport.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * Common short words excluded from auto-generated {@code hasTool} predicates. These appear in
   * many tool names but carry no discriminating intent signal.
   */
  private static final Set<String> SKIP_WORDS =
      Set.of(
          "get", "set", "list", "fetch", "a", "an", "the", "by", "in", "to", "from", "for", "of",
          "on", "at", "up");

  private final String name;
  private final McpClient client;
  private final boolean available;

  // ── Private constructor — use static factories ────────────────────────────

  private McpClientSupport(final String name, final McpClient client, final boolean available) {
    this.name = name;
    this.client = client;
    this.available = available;
  }

  // ── Static factories ──────────────────────────────────────────────────────

  /**
   * Creates a support instance backed by a <strong>stdio transport</strong>.
   *
   * <p>The {@code command} list is passed directly to {@link StdioMcpTransport}; the process is
   * started immediately. A {@code listTools()} call verifies the connection before the instance is
   * returned. If anything fails, an instance with {@link #isAvailable()} returning {@code false} is
   * returned rather than throwing.
   *
   * @param name display name used in log messages (typically the JAR basename)
   * @param command the command to launch, e.g. {@code ["java", "-jar", "/tmp/server.jar"]}
   * @param timeout per-tool-call execution timeout
   * @param clientVersion version string reported to the server during the MCP handshake
   * @return a configured {@code McpClientSupport}; never {@code null}
   */
  @SuppressWarnings("PMD.OnlyOneReturn")
  public static McpClientSupport forStdio(
      final String name,
      final List<String> command,
      final Duration timeout,
      final String clientVersion) {
    try {
      final McpTransport transport =
          new StdioMcpTransport.Builder().command(command).logEvents(false).build();

      final McpClient client =
          new DefaultMcpClient.Builder()
              .transport(transport)
              .clientName("mcpclient")
              .clientVersion(clientVersion)
              .toolExecutionTimeout(timeout)
              .build();

      final List<ToolSpecification> tools = client.listTools();
      log.info(
          "McpClientSupport[{}]: connected via stdio, tools={}",
          name,
          tools.stream().map(ToolSpecification::name).toList());

      return new McpClientSupport(name, client, true);

    } catch (Exception e) {
      log.warn("McpClientSupport[{}]: stdio connection failed — {}", name, e.getMessage());
      return new McpClientSupport(name, null, false);
    }
  }

  /**
   * Creates a support instance backed by the <strong>Streamable HTTP transport</strong>.
   *
   * <p>Sends all JSON-RPC 2.0 messages as {@code POST /mcp} requests with {@code Content-Type:
   * application/json}. Captures the {@code Mcp-Session-Id} header from the {@code initialize}
   * response and attaches it to every subsequent request for session continuity.
   *
   * <p>A {@code listTools()} call is made immediately to verify connectivity. If anything fails, an
   * instance with {@link #isAvailable()} returning {@code false} is returned rather than throwing.
   *
   * @param name display name for log messages
   * @param baseUrl base URL of the MCP HTTP server, e.g. {@code "http://host:8090"}
   * @param timeout per-tool-call execution timeout (also used for initialize / tools/list)
   * @return a configured {@code McpClientSupport}; never {@code null}
   */
  @SuppressWarnings("PMD.OnlyOneReturn")
  public static McpClientSupport forHttp(
      final String name, final String baseUrl, final Duration timeout) {
    try {
      final McpClient client = new StreamableHttpMcpClient(baseUrl, timeout);
      final List<ToolSpecification> tools = client.listTools();
      log.info(
          "McpClientSupport[{}]: connected via HTTP, tools={}",
          name,
          tools.stream().map(ToolSpecification::name).toList());
      return new McpClientSupport(name, client, true);
    } catch (Exception e) {
      log.warn("McpClientSupport[{}]: HTTP connection failed — {}", name, e.getMessage());
      return new McpClientSupport(name, null, false);
    }
  }

  // ── Public API ────────────────────────────────────────────────────────────

  /**
   * Returns the display name of this client (typically the JAR filename without extension).
   *
   * @return display name; never {@code null}
   */
  public String name() {
    return name;
  }

  /**
   * Returns {@code true} if the connection to the external server was established successfully and
   * tool calls can be made.
   *
   * @return {@code true} when operational
   */
  public boolean isAvailable() {
    return available;
  }

  /**
   * Fetches the tool list from the connected server and converts each {@link ToolSpecification} to
   * a {@link ToolDefinition}.
   *
   * <p>The {@code hasTool} predicate for each tool is auto-generated from significant words in the
   * tool name. The executor delegates back to {@link #executeAsContent(String, JsonNode)}.
   *
   * @return list of {@link ToolDefinition} instances; empty if the client is unavailable
   */
  public List<ToolDefinition> buildToolDefinitions() {
    final List<ToolDefinition> result;
    if (!available || client == null) {
      result = List.of();
    } else {
      final List<ToolDefinition> mutable = new ArrayList<>();
      try {
        for (final ToolSpecification spec : client.listTools()) {
          mutable.add(toToolDefinition(spec));
          log.debug("McpClientSupport[{}]: registered tool '{}'", name, spec.name());
        }
      } catch (Exception e) {
        log.warn("McpClientSupport[{}]: failed to list tools — {}", name, e.getMessage());
      }
      result = List.copyOf(mutable);
    }
    return result;
  }

  /**
   * Executes the named tool on the external server and wraps the result as an MCP content-block
   * {@link ArrayNode}.
   *
   * <p>If the client is unavailable or if the call fails, an error text block is returned rather
   * than throwing, allowing callers to return a graceful response.
   *
   * @param toolName the MCP tool name to call
   * @param arguments the tool arguments as a {@link JsonNode} object
   * @return MCP content-block array with the tool result or an error message
   */
  @SuppressWarnings("PMD.OnlyOneReturn")
  public ArrayNode executeAsContent(final String toolName, final JsonNode arguments) {
    final JsonNodeFactory factory = JsonNodeFactory.instance;
    if (!available || client == null) {
      return factory
          .arrayNode()
          .add(factory.objectNode().put("type", "text").put("text", name + " is unavailable."));
    }
    try {
      final String argsJson = MAPPER.writeValueAsString(arguments);
      log.info("McpClientSupport[{}]: calling tool='{}' args={}", name, toolName, argsJson);

      final String result =
          client.executeTool(
              ToolExecutionRequest.builder()
                  .id(UUID.randomUUID().toString())
                  .name(toolName)
                  .arguments(argsJson)
                  .build());

      log.info(
          "McpClientSupport[{}]: tool='{}' returned {} chars",
          name,
          toolName,
          result != null ? result.length() : 0);

      return factory
          .arrayNode()
          .add(factory.objectNode().put("type", "text").put("text", result != null ? result : ""));

    } catch (Exception e) {
      log.error("McpClientSupport[{}]: tool '{}' failed: {}", name, toolName, e.getMessage(), e);
      return factory
          .arrayNode()
          .add(
              factory
                  .objectNode()
                  .put("type", "text")
                  .put("text", "Tool execution failed: " + e.getMessage()));
    }
  }

  /**
   * Performs a live health check by calling {@code listTools()} on the server.
   *
   * <p>For stdio servers the JSON-RPC round-trip is typically a few milliseconds. If the subprocess
   * has died, the transport throws quickly (broken-pipe / EOF). This method is blocking; callers
   * should wrap it in a {@code CompletableFuture} with an {@code orTimeout} to bound the probe
   * window.
   *
   * @return {@code "up [tool1, tool2, ...]"} on success, or {@code "down"} on any failure
   */
  public String liveStatus() {
    final String status;
    if (client == null) {
      status = "down";
    } else {
      String liveResult;
      try {
        final List<ToolSpecification> tools = client.listTools();
        final String names =
            tools.stream()
                .map(ToolSpecification::name)
                .collect(java.util.stream.Collectors.joining(", "));
        liveResult = "up [" + names + "]";
      } catch (Exception e) {
        log.debug("McpClientSupport[{}]: live check failed — {}", name, e.getMessage());
        liveResult = "down";
      }
      status = liveResult;
    }
    return status;
  }

  /** Closes the MCP client and terminates the subprocess (if stdio transport). */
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
   * Extracts a JAR resource from the classpath to a temporary file so it can be launched as a
   * subprocess. Resources embedded in a fat-JAR cannot be exec'd directly.
   *
   * @param resourcePath classpath-relative path, e.g. {@code "/mcp/server.jar"}
   * @return path of the extracted temp file
   * @throws IOException if the resource is missing or cannot be written
   */
  public static Path extractJar(final String resourcePath) throws IOException {
    try (InputStream inputStream = McpClientSupport.class.getResourceAsStream(resourcePath)) {
      if (inputStream == null)
        throw new IOException("Classpath resource not found: " + resourcePath);
      final Path dest = Files.createTempFile("mcp-", ".jar");
      dest.toFile().deleteOnExit();
      Files.copy(inputStream, dest, StandardCopyOption.REPLACE_EXISTING);
      return dest;
    }
  }

  // ── ToolDefinition construction ───────────────────────────────────────────

  private ToolDefinition toToolDefinition(final ToolSpecification spec) {
    final List<ToolParameter> params = extractParameters(spec);
    final Predicate<String> pred = predicateFromName(spec.name());
    final String desc = spec.description() != null ? spec.description() : spec.name();
    final String toolName = spec.name();

    return ToolDefinition.of(
        toolName, desc, params, pred, (args, key) -> executeAsContent(toolName, args));
  }

  /**
   * Extracts {@link ToolParameter} instances from a {@link ToolSpecification}.
   *
   * <p>Uses {@link ToolSpecification#parameters()} which returns a {@link JsonObjectSchema}. Each
   * entry in {@code properties()} is a {@link JsonSchemaElement} subtype; the description is read
   * via a pattern switch since {@code JsonSchemaElement} itself does not declare a {@code
   * description()} method.
   *
   * @param spec the tool specification from the remote server
   * @return an unmodifiable list of parameters; empty if the spec has no schema
   */
  private static List<ToolParameter> extractParameters(final ToolSpecification spec) {
    final JsonObjectSchema schema = spec.parameters();
    final List<ToolParameter> result;
    if (schema == null || schema.properties() == null) {
      result = List.of();
    } else {
      final List<ToolParameter> mutable = new ArrayList<>();
      for (final Map.Entry<String, JsonSchemaElement> entry : schema.properties().entrySet()) {
        final String name = entry.getKey();
        final String desc = descriptionOf(entry.getValue());
        mutable.add(new ToolParameter(name, desc != null ? desc : ""));
      }
      result = List.copyOf(mutable);
    }
    return result;
  }

  /**
   * Extracts the {@code description} from any {@link JsonSchemaElement} subtype. Every known
   * concrete type exposes {@code description()}, but the interface itself does not declare the
   * method, so a pattern switch is required.
   *
   * @param element a schema element from {@link JsonObjectSchema#properties()}
   * @return the description string, or {@code null} if the type is unrecognized
   */
  private static String descriptionOf(final JsonSchemaElement element) {
    return switch (element) {
      case JsonStringSchema stringSchema -> stringSchema.description();
      case JsonNumberSchema numberSchema -> numberSchema.description();
      case JsonIntegerSchema integerSchema -> integerSchema.description();
      case JsonBooleanSchema booleanSchema -> booleanSchema.description();
      case JsonArraySchema arraySchema -> arraySchema.description();
      case JsonEnumSchema enumSchema -> enumSchema.description();
      case JsonObjectSchema objectSchema -> objectSchema.description();
      default -> null;
    };
  }

  // ── Streamable HTTP MCP client ────────────────────────────────────────────

  /**
   * Implements the MCP Streamable HTTP transport (2024-11-05).
   *
   * <p>All JSON-RPC 2.0 messages are sent as {@code POST /mcp} with {@code Content-Type:
   * application/json} and {@code Accept: application/json}. The server returns plain JSON responses
   * (no SSE stream) because the {@code Accept} header does not include {@code text/event-stream}.
   * The {@code Mcp-Session-Id} header received in the {@code initialize} response is attached to
   * every subsequent request.
   */
  private static final class StreamableHttpMcpClient implements McpClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEXT_CONTENT_TYPE = "text";

    private final String mcpUrl;
    private final Duration timeout;
    private final java.net.http.HttpClient http;
    private final AtomicLong idGen = new AtomicLong(1);
    private volatile String sessionId;

    StreamableHttpMcpClient(final String baseUrl, final Duration timeout) throws Exception {
      this.mcpUrl = baseUrl.endsWith("/mcp") ? baseUrl : baseUrl + "/mcp";
      this.timeout = timeout;
      this.http =
          java.net.http.HttpClient.newBuilder()
              .connectTimeout(Duration.ofSeconds(10))
              .version(java.net.http.HttpClient.Version.HTTP_1_1)
              .build();

      final ObjectNode params = MAPPER.createObjectNode();
      params.put("protocolVersion", "2024-11-05");
      params.set("capabilities", MAPPER.createObjectNode());
      final ObjectNode info =
          MAPPER.createObjectNode().put("name", "mcpclient").put("version", "1.0.0");
      params.set("clientInfo", info);

      final HttpResponse<String> resp = post(buildRequest("initialize", params), null);
      this.sessionId = resp.headers().firstValue("Mcp-Session-Id").orElse(null);
      checkError(resp.body(), "initialize");
    }

    @Override
    public List<ToolSpecification> listTools() {
      try {
        final HttpResponse<String> resp =
            post(buildRequest("tools/list", MAPPER.createObjectNode()), sessionId);
        checkError(resp.body(), "tools/list");
        final List<ToolSpecification> specs = new ArrayList<>();
        for (final JsonNode tool : MAPPER.readTree(resp.body()).path("result").path("tools")) {
          specs.add(toToolSpec(tool));
        }
        return specs;
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException("tools/list failed: " + e.getMessage(), e);
      }
    }

    @Override
    public String executeTool(final ToolExecutionRequest req) {
      try {
        final ObjectNode params = MAPPER.createObjectNode();
        params.put("name", req.name());
        params.set(
            "arguments",
            MAPPER.readTree(
                req.arguments() != null && !req.arguments().isBlank() ? req.arguments() : "{}"));
        final HttpResponse<String> resp = post(buildRequest("tools/call", params), sessionId);
        checkError(resp.body(), "tools/call");
        final StringBuilder contentBuilder = new StringBuilder();
        for (final JsonNode item : MAPPER.readTree(resp.body()).path("result").path("content")) {
          if (TEXT_CONTENT_TYPE.equals(item.path("type").asText()))
            contentBuilder.append(item.path("text").asText());
        }
        return contentBuilder.toString();
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException("tools/call failed: " + e.getMessage(), e);
      }
    }

    @Override
    public void close() {}

    // ── Helpers ───────────────────────────────────────────────────────────

    private ObjectNode buildRequest(final String method, final JsonNode params) {
      final ObjectNode node = MAPPER.createObjectNode();
      node.put("jsonrpc", "2.0");
      node.put("id", idGen.getAndIncrement());
      node.put("method", method);
      node.set("params", params);
      return node;
    }

    private HttpResponse<String> post(final ObjectNode body, final String sid) throws Exception {
      final HttpRequest.Builder requestBuilder =
          HttpRequest.newBuilder()
              .uri(URI.create(mcpUrl))
              .header("Content-Type", "application/json")
              .header("Accept", "application/json")
              .timeout(timeout)
              .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
      if (sid != null) requestBuilder.header("Mcp-Session-Id", sid);
      return http.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void checkError(final String responseBody, final String method)
        throws Exception {
      final JsonNode node = MAPPER.readTree(responseBody);
      if (node.has("error")) {
        throw new RuntimeException(
            method + " error: " + node.path("error").path("message").asText(responseBody));
      }
    }

    private static ToolSpecification toToolSpec(final JsonNode tool) {
      return ToolSpecification.builder()
          .name(tool.path("name").asText())
          .description(tool.path("description").asText(""))
          .parameters(parseSchema(tool.path("inputSchema")))
          .build();
    }

    private static JsonObjectSchema parseSchema(final JsonNode schema) {
      final JsonObjectSchema result;
      if (schema.isMissingNode() || schema.isNull()) {
        result = JsonObjectSchema.builder().build();
      } else {
        final Map<String, JsonSchemaElement> props = new LinkedHashMap<>();
        schema
            .path("properties")
            .fields()
            .forEachRemaining(e -> props.put(e.getKey(), parseElement(e.getValue())));
        final List<String> required = new ArrayList<>();
        schema.path("required").forEach(r -> required.add(r.asText()));
        result = JsonObjectSchema.builder().addProperties(props).required(required).build();
      }
      return result;
    }

    private static JsonSchemaElement parseElement(final JsonNode node) {
      final String desc = node.path("description").asText("");
      return switch (node.path("type").asText("string")) {
        case "integer" -> JsonIntegerSchema.builder().description(desc).build();
        case "number" -> JsonNumberSchema.builder().description(desc).build();
        case "boolean" -> JsonBooleanSchema.builder().description(desc).build();
        case "array" ->
            JsonArraySchema.builder()
                .description(desc)
                .items(JsonStringSchema.builder().build())
                .build();
        default -> JsonStringSchema.builder().description(desc).build();
      };
    }
  }

  /**
   * Derives a {@code hasTool} predicate from significant words in the tool name.
   *
   * <p>The tool name is split on {@code _}, common short words are filtered out, and a predicate is
   * built that returns {@code true} if the prompt contains any of the remaining words. For example,
   * {@code get_weather_forecast} produces a predicate matching prompts containing "weather" or
   * "forecast".
   *
   * <p>If no significant words remain after filtering, the predicate always returns {@code false}.
   *
   * @param toolName the MCP tool name, e.g. {@code "get_weather_forecast"}
   * @return a prompt-matching predicate; never {@code null}
   */
  static Predicate<String> predicateFromName(final String toolName) {
    final List<String> keywords =
        Arrays.stream(toolName.toLowerCase(Locale.ROOT).split("_"))
            .filter(w -> w.length() > 2 && !SKIP_WORDS.contains(w))
            .distinct()
            .toList();

    final Predicate<String> result;
    if (keywords.isEmpty()) {
      result = prompt -> false;
    } else {
      result =
          prompt -> {
            if (prompt == null || prompt.isBlank()) return false;
            final String lower = prompt.toLowerCase(Locale.ROOT);
            return keywords.stream().anyMatch(lower::contains);
          };
    }
    return result;
  }
}
