/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This library is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This library is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License along
 * with this library. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.concurrent.Callable;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolErrors;
import net.blantz.mcp.api.ToolParameter;
import org.jspecify.annotations.Nullable;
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
 *       #forHttp(String, String, Duration, List)} when an HTTP transport is needed.
 * </ul>
 *
 * <h2>Tool discovery</h2>
 *
 * {@link #buildToolDefinitions()} calls {@code listTools()} on the connected server and converts
 * each {@link ToolSpecification} to a {@link ToolDefinition}:
 *
 * <ul>
 *   <li>Name and description come directly from the server's tool spec.
 *   <li>Parameters are extracted from {@link ToolSpecification#parameters()} properties, with
 *       optionality preserved from the schema's {@code required} array.
 *   <li>The {@code hasTool} predicate is auto-derived from significant words in the tool name (e.g.
 *       {@code get_weather_forecast} → prompts containing "weather" or "forecast" trigger the
 *       tool).
 * </ul>
 *
 * <h2>Lifecycle</h2>
 *
 * Instances are created by the static factories. Callers must invoke {@link #close()} when done
 * (managed automatically by {@link ExternalMcpRegistry} via {@code @PreDestroy}).
 *
 * <p>The HTTP transport is LangChain4j's own {@link StreamableHttpMcpTransport}.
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
          "on", "at", "up", "with", "and", "into");

  private final String name;

  /**
   * Builds a fresh, connected {@link McpClient} (new transport, new session), or throws. {@code
   * null} for stdio clients, which rely on langchain4j's own subprocess health check instead.
   */
  private final @Nullable Callable<McpClient> reconnectFactory;

  // Guards reconnectBackoff and the client swap in maintainConnection().
  private final Object reconnectLock = new Object();
  private final ReconnectBackoff reconnectBackoff;

  // Swapped by maintainConnection() on reconnect; read by tool calls on request threads. {@code
  // null} while there is no connection, so it alone says whether this client is available.
  private volatile @Nullable McpClient client;
  private volatile boolean matchAllKeywords;

  // ── Private constructors — use static factories ───────────────────────────

  private McpClientSupport(final String name, final @Nullable McpClient client) {
    this(name, client, null, System::nanoTime);
  }

  /**
   * Full constructor. Package-private so tests can supply a controllable factory and clock.
   *
   * @param name display name for log messages
   * @param client the initial, connected client, or {@code null} if the first connection failed
   * @param reconnectFactory builds a fresh connected client, or {@code null} to disable reconnects
   * @param nanoClock monotonic time source, in nanoseconds
   */
  McpClientSupport(
      final String name,
      final @Nullable McpClient client,
      final @Nullable Callable<McpClient> reconnectFactory,
      final LongSupplier nanoClock) {
    this.name = name;
    this.client = client;
    this.reconnectFactory = reconnectFactory;
    this.reconnectBackoff = new ReconnectBackoff(nanoClock);
  }

  // ── Static factories ──────────────────────────────────────────────────────

  /**
   * How long a stdio server's handshake step may take by default: LangChain4j's own default, kept
   * so callers that don't set one see no change.
   */
  public static final Duration DEFAULT_STARTUP_TIMEOUT = Duration.ofSeconds(30);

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
  public static McpClientSupport forStdio(
      final String name,
      final List<String> command,
      final Duration timeout,
      final String clientVersion) {
    return forStdio(name, command, timeout, clientVersion, DEFAULT_STARTUP_TIMEOUT);
  }

  /**
   * As {@link #forStdio(String, List, Duration, String)}, waiting at most {@code startupTimeout}
   * for each step of the server's handshake: LangChain4j's protocol detection ({@code
   * server/discover}), then {@code initialize}. A process that dies at once (not an MCP server)
   * waits for both, so twice this.
   *
   * @param name display name used in log messages (typically the JAR basename)
   * @param command the command to launch, e.g. {@code ["java", "-jar", "/tmp/server.jar"]}
   * @param timeout per-tool-call execution timeout
   * @param clientVersion version string reported to the server during the MCP handshake
   * @param startupTimeout how long each handshake step may take; {@code null} or zero (a registry
   *     made outside Spring) means {@link #DEFAULT_STARTUP_TIMEOUT}
   * @return a configured {@code McpClientSupport}; never {@code null}
   */
  @SuppressWarnings("PMD.OnlyOneReturn")
  public static McpClientSupport forStdio(
      final String name,
      final List<String> command,
      final Duration timeout,
      final String clientVersion,
      final Duration startupTimeout) {
    try {
      final McpTransport transport =
          new StdioMcpTransport.Builder().command(command).logEvents(false).build();

      final McpClient client =
          new DefaultMcpClient.Builder()
              .transport(transport)
              .clientName("mcpclient")
              .clientVersion(clientVersion)
              .toolExecutionTimeout(timeout)
              .initializationTimeout(McpClients.startupTimeoutOrDefault(startupTimeout))
              .subscribeToToolListChanges(false)
              .subscribeToPromptListChanges(false)
              .subscribeToResourceListChanges(false)
              .build();

      final List<ToolSpecification> tools = client.listTools();
      log.info(
          "McpClientSupport[{}]: connected via stdio, tools={}",
          name,
          tools.stream().map(ToolSpecification::name).toList());

      return new McpClientSupport(name, client);

    } catch (Exception e) {
      log.warn("McpClientSupport[{}]: stdio connection failed — {}", name, e.getMessage());
      return new McpClientSupport(name, null);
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
   * <p>langchain4j's built-in auto health check is disabled for HTTP clients: its reconnect reuses
   * the same transport (and its stale session state), which some servers — GitHub's among them —
   * reject with HTTP 400 forever after a network blip. Instead the owner calls {@link
   * #maintainConnection()} periodically, which replaces the whole client on failure.
   *
   * @param name display name for log messages
   * @param baseUrl base URL of the MCP HTTP server, e.g. {@code "http://host:8090"}
   * @param timeout per-tool-call execution timeout (also used for initialize / tools/list)
   * @param headers extra HTTP headers to send on every request, each in {@code "Name: Value"} form
   *     (e.g. {@code "X-API-Key: secret"} or {@code "Authorization: Bearer ..."}); may be {@code
   *     null} or empty. Blank or malformed entries are ignored.
   * @return a configured {@code McpClientSupport}; never {@code null}
   */
  public static McpClientSupport forHttp(
      final String name, final String baseUrl, final Duration timeout, final List<String> headers) {
    return forHttp(name, baseUrl, timeout, headers, null);
  }

  /**
   * Same as {@link #forHttp(String, String, Duration, List)}, but pins the MCP protocol version.
   *
   * @param name display name for log messages
   * @param baseUrl base URL of the MCP HTTP server, e.g. {@code "http://host:8090"}
   * @param timeout per-tool-call execution timeout (also used for initialize / tools/list)
   * @param headers extra HTTP headers ({@code "Name: Value"} form); may be {@code null} or empty
   * @param protocolVersion MCP protocol version to use, e.g. {@code "2025-11-25"}; {@code null} or
   *     blank lets langchain4j auto-detect it (an extra round trip on every connect, and a probe
   *     some servers do not tolerate)
   * @return a configured {@code McpClientSupport}; never {@code null}
   */
  @SuppressWarnings("PMD.OnlyOneReturn")
  public static McpClientSupport forHttp(
      final String name,
      final String baseUrl,
      final Duration timeout,
      final List<String> headers,
      final @Nullable String protocolVersion) {
    final Callable<McpClient> factory =
        () -> connectHttp(name, baseUrl, timeout, headers, protocolVersion);
    try {
      return new McpClientSupport(name, factory.call(), factory, System::nanoTime);
    } catch (Exception e) {
      log.warn("McpClientSupport[{}]: HTTP connection failed — {}", name, e.getMessage(), e);
      return new McpClientSupport(name, null, factory, System::nanoTime);
    }
  }

  /**
   * Builds a brand-new HTTP transport and client and verifies it with {@code listTools()}.
   *
   * @return a connected client
   * @throws Exception if the connection or tool listing fails; the half-built client is closed
   */
  private static McpClient connectHttp(
      final String name,
      final String baseUrl,
      final Duration timeout,
      final List<String> headers,
      final @Nullable String protocolVersion)
      throws Exception {
    final String mcpUrl = baseUrl.endsWith("/mcp") ? baseUrl : baseUrl + "/mcp";
    final McpTransport transport =
        new StreamableHttpMcpTransport.Builder()
            .url(mcpUrl)
            .customHeaders(parseHeaders(headers))
            .timeout(timeout)
            .build();

    final DefaultMcpClient.Builder builder =
        new DefaultMcpClient.Builder()
            .transport(transport)
            .clientName("mcpclient")
            .clientVersion("1.0.0")
            .toolExecutionTimeout(timeout)
            .autoHealthCheck(false)
            .subscribeToToolListChanges(false)
            .subscribeToPromptListChanges(false)
            .subscribeToResourceListChanges(false);
    if (protocolVersion != null) {
      builder.protocolVersion(protocolVersion.trim()); // blank: langchain4j auto-detects
    }
    return verified(name, builder.build());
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
    return client != null;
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
    final McpClient current = client;
    if (current == null) {
      result = List.of();
    } else {
      final List<ToolDefinition> mutable = new ArrayList<>();
      try {
        if (current instanceof DefaultMcpClient cached) {
          // LangChain4j keeps the first list; without this a server's new tools are never seen
          // (Ai-router#7).
          cached.evictToolListCache();
        }
        for (final ToolSpecification spec : current.listTools()) {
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
   * than throwing, allowing callers to return a graceful response. A failure's block is marked via
   * {@link ToolErrors}, so an MCP server relaying it reports {@code isError: true}.
   *
   * @param toolName the MCP tool name to call
   * @param arguments the tool arguments as a {@link JsonNode} object
   * @return MCP content-block array with the tool result or an error message
   */
  @SuppressWarnings("PMD.OnlyOneReturn")
  public ArrayNode executeAsContent(final String toolName, final JsonNode arguments) {
    final JsonNodeFactory factory = JsonNodeFactory.instance;
    final McpClient current = client;
    if (current == null) {
      return factory
          .arrayNode()
          .add(
              factory
                  .objectNode()
                  .put("type", "text")
                  .put("text", name + " is unavailable.")
                  .put(ToolErrors.FLAG, true));
    }
    try {
      final String argsJson = MAPPER.writeValueAsString(arguments);
      log.info("McpClientSupport[{}]: calling tool='{}' args={}", name, toolName, argsJson);

      final ToolExecutionResult executionResult =
          current.executeTool(
              ToolExecutionRequest.builder()
                  .id(UUID.randomUUID().toString())
                  .name(toolName)
                  .arguments(argsJson)
                  .build());
      final String result = executionResult != null ? executionResult.resultText() : null;
      final boolean isError = executionResult != null && executionResult.isError();
      final String text = result != null ? result : "";

      logMeta(toolName, executionResult);
      if (isError) {
        log.warn("McpClientSupport[{}]: tool='{}' reported an error: {}", name, toolName, text);
        return ToolErrors.errorContent("Tool execution failed: " + text);
      }
      log.info("McpClientSupport[{}]: tool='{}' returned {} chars", name, toolName, text.length());
      return factory.arrayNode().add(factory.objectNode().put("type", "text").put("text", text));

    } catch (Exception e) {
      log.error("McpClientSupport[{}]: tool '{}' failed: {}", name, toolName, e.getMessage(), e);
      return ToolErrors.errorContent("Tool execution failed: " + e.getMessage());
    }
  }

  /**
   * Logs the tool result's {@code _meta} attributes, if the server sent any.
   *
   * <p>Since langchain4j-mcp 1.19.0, {@link ToolExecutionResult#attributes()} is populated from the
   * MCP {@code tools/call} response's {@code _meta} field (previously always empty for MCP-sourced
   * results). There is no channel to propagate this further — {@link ToolDefinition#executeTool()}
   * returns a plain {@link ArrayNode} of content blocks with no metadata slot — so this is
   * observability only: a visible record of what a server attached, in case it becomes relevant to
   * a future tool.
   *
   * @param toolName the tool that was called, for the log line
   * @param executionResult the result to inspect; a {@code null} result is a no-op
   */
  private void logMeta(final String toolName, final ToolExecutionResult executionResult) {
    if (executionResult == null) {
      return;
    }
    // Never null: langchain4j defaults it to an empty map.
    final Map<String, Object> attributes = executionResult.attributes();
    if (!attributes.isEmpty()) {
      log.info("McpClientSupport[{}]: tool='{}' _meta={}", name, toolName, attributes);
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
    final McpClient current = client;
    if (current == null) {
      status = "down";
    } else {
      String liveResult;
      try {
        final List<ToolSpecification> tools = current.listTools();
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

  /**
   * Returns whether this client can rebuild its connection via {@link #maintainConnection()}. True
   * for HTTP clients; false for stdio clients, which use langchain4j's subprocess health check.
   *
   * @return {@code true} if reconnects are supported
   */
  public boolean isReconnectable() {
    return reconnectFactory != null;
  }

  /**
   * Health-checks the connection and, if it is broken, replaces it with a brand-new client.
   *
   * <p>Intended to be called on a fixed schedule. A healthy client costs one {@code ping}. After a
   * failure, reconnects back off exponentially (see {@link ReconnectBackoff}); calls made before
   * the next attempt is due return immediately. Each failure is logged as a single line (no stack
   * trace) so a long outage does not flood the log.
   *
   * <p>A no-op for clients that are not {@linkplain #isReconnectable() reconnectable}.
   *
   * @return {@code true} if this call established a new connection, so the caller can register the
   *     server's tools if it could not do so at startup
   */
  // NullAssignment: a null client is how this class says "unavailable"; tool calls made while a
  // broken connection is replaced must see that, not the closed client.
  @SuppressWarnings({"PMD.OnlyOneReturn", "PMD.NullAssignment"})
  public boolean maintainConnection() {
    final Callable<McpClient> factory = reconnectFactory;
    if (factory == null) {
      return false;
    }
    synchronized (reconnectLock) {
      boolean reconnected = false;
      final McpClient current = client;
      if (reconnectBackoff.isDue() && (current == null || !isHealthy(current))) {
        if (current != null) {
          client = null; // unavailable to tool calls while it is replaced
          closeQuietly(current);
        }
        client = reconnect(factory);
        reconnected = client != null;
      }
      return reconnected;
    }
  }

  /**
   * Pings the client.
   *
   * @param current the client to check
   * @return {@code true} if it answered
   */
  private boolean isHealthy(final McpClient current) {
    boolean healthy = true;
    try {
      current.checkHealth();
    } catch (Exception e) {
      log.warn(
          "McpClientSupport[{}]: health check failed — {}; reconnecting",
          name,
          McpClients.rootMessage(e));
      healthy = false;
    }
    return healthy;
  }

  /**
   * Builds a fresh client via the factory, updating the backoff schedule.
   *
   * @return the new client, or {@code null} if the attempt failed
   */
  private @Nullable McpClient reconnect(final Callable<McpClient> factory) {
    McpClient replacement = null;
    try {
      replacement = factory.call();
      log.info(
          "McpClientSupport[{}]: reconnected after {} failed attempt(s)",
          name,
          reconnectBackoff.consecutiveFailures());
      reconnectBackoff.recordSuccess();
    } catch (Exception e) {
      final Duration delay = reconnectBackoff.recordFailure();
      log.warn(
          "McpClientSupport[{}]: reconnect attempt {} failed — {}; next attempt in {}s",
          name,
          reconnectBackoff.consecutiveFailures(),
          McpClients.rootMessage(e),
          delay.toSeconds());
    }
    return replacement;
  }

  /** Closes the MCP client and terminates the subprocess (if stdio transport). */
  @Override
  public void close() {
    final McpClient current = client;
    if (current != null) {
      try {
        current.close();
        log.info("McpClientSupport[{}]: closed", name);
      } catch (Exception e) {
        log.warn("McpClientSupport[{}]: error closing — {}", name, e.getMessage());
      }
    }
  }

  /**
   * Verifies a freshly built HTTP client with {@code listTools()}.
   *
   * @param name display name for log messages
   * @param client the client to verify
   * @return {@code client}, once it has listed its tools
   * @throws Exception if the tool listing fails; {@code client} is closed first
   */
  static McpClient verified(final String name, final McpClient client) throws Exception {
    try {
      final List<ToolSpecification> tools = client.listTools();
      log.info(
          "McpClientSupport[{}]: connected via HTTP, tools={}",
          name,
          tools.stream().map(ToolSpecification::name).toList());
      return client;
    } catch (Exception e) {
      closeQuietly(client);
      throw e;
    }
  }

  /**
   * Closes a client, ignoring any error; used when discarding a broken connection.
   *
   * @param mcpClient the client to close
   */
  private static void closeQuietly(final McpClient mcpClient) {
    try {
      mcpClient.close();
    } catch (Exception e) {
      log.debug("McpClientSupport: ignoring error closing discarded client — {}", e.getMessage());
    }
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  /**
   * Parses a list of {@code "Name: Value"} header strings into an ordered name→value map, for
   * {@link StreamableHttpMcpTransport.Builder#customHeaders(Map)}.
   *
   * <p>Each entry is split on its first {@code ':'}; the name and value are trimmed. Entries that
   * are {@code null}, blank, or lack a {@code ':'} (or have a blank name) are skipped with a
   * warning. Later entries with the same name override earlier ones. A {@code null} input yields an
   * empty map.
   *
   * @param headers raw header lines, e.g. {@code ["X-API-Key: secret", "Authorization: Bearer x"]}
   * @return an insertion-ordered map of header name to value; never {@code null}
   */
  static Map<String, String> parseHeaders(final List<String> headers) {
    final Map<String, String> result = new LinkedHashMap<>();
    for (final String raw : headers == null ? List.<String>of() : headers) {
      if (raw == null || raw.isBlank()) {
        continue;
      }
      final int colon = raw.indexOf(':');
      if (colon < 0) {
        log.warn("McpClientSupport: ignoring malformed header (no ':'): {}", raw);
        continue;
      }
      final String key = raw.substring(0, colon).trim();
      final String value = raw.substring(colon + 1).trim();
      if (key.isEmpty()) {
        log.warn("McpClientSupport: ignoring header with blank name: {}", raw);
        continue;
      }
      result.put(key, value);
    }
    return result;
  }

  /**
   * Extracts a JAR resource from the classpath to a temporary file so it can be launched as a
   * subprocess. Resources embedded in a fat-JAR cannot be exec'd directly.
   *
   * <p>The temp file is deleted when the JVM exits normally, but a JVM that is killed or crashes
   * leaves it behind (~24 MB each for the bundled mcpsample). So the first call in each JVM first
   * removes every {@code mcp-*.jar} left in the temp directory by earlier runs. It runs once,
   * before any extraction, so a jar this JVM already extracted — for another registry, or for a
   * second bundled server — is never deleted out from under its running process. See {@link
   * StaleJars}.
   *
   * @param resourcePath classpath-relative path, e.g. {@code "/mcp/server.jar"}
   * @return path of the extracted temp file
   * @throws IOException if the resource is missing or cannot be written
   */
  public static Path extractJar(final String resourcePath) throws IOException {
    try (InputStream inputStream = McpClientSupport.class.getResourceAsStream(resourcePath)) {
      if (inputStream == null)
        throw new IOException("Classpath resource not found: " + resourcePath);
      StaleJars.removeOnce();
      final Path dest = Files.createTempFile("mcp-", ".jar");
      dest.toFile().deleteOnExit();
      Files.copy(inputStream, dest, StandardCopyOption.REPLACE_EXISTING);
      return dest;
    }
  }

  // ── ToolDefinition construction ───────────────────────────────────────────

  /**
   * Makes this client's tools match a prompt only when it contains every significant word of the
   * tool's name ({@code mcp.http.servers[N].keyword-match=all}). Applies to tool definitions built
   * after the call.
   *
   * @param all {@code true} to require every keyword
   */
  public void setMatchAllKeywords(final boolean all) {
    this.matchAllKeywords = all;
  }

  private ToolDefinition toToolDefinition(final ToolSpecification spec) {
    final List<ToolParameter> params = RemoteToolSchemas.parameters(spec);
    final Predicate<String> pred = predicateFromName(spec.name(), matchAllKeywords);
    final String desc = spec.description() != null ? spec.description() : spec.name();
    final String toolName = spec.name();

    return ToolDefinition.of(
        toolName, desc, params, pred, (args, key) -> executeAsContent(toolName, args), name);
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
    return predicateFromName(toolName, false);
  }

  /**
   * Derives a {@code hasTool} predicate as {@link #predicateFromName(String)} does, or, when {@code
   * all} is set, one that requires every significant word of the name: {@code create_app} then
   * needs both "create" and "app", so "a Spring Boot app" alone no longer triggers it.
   *
   * @param toolName the MCP tool name
   * @param all {@code true} to require every keyword
   * @return a prompt-matching predicate; never {@code null}
   */
  static Predicate<String> predicateFromName(final String toolName, final boolean all) {
    final List<String> keywords =
        Arrays.stream(toolName.toLowerCase(Locale.ROOT).split("_"))
            .filter(w -> w.length() > 2 && !SKIP_WORDS.contains(w))
            .distinct()
            .toList();

    final Predicate<String> result;
    if (keywords.isEmpty()) {
      result = prompt -> false;
    } else {
      // A single generic word (e.g. "review", "comment") is enough to false-positive on an
      // unrelated prompt once a tool name decomposes into three or more keywords — require a
      // majority (capped at 3) in that case. Short, specific two-word names (e.g.
      // "weather"/"forecast") keep matching on any one keyword, since either alone is a strong
      // enough signal and follow-up prompts often carry only one of the two.
      // (n + 1) / 2 is 1 for one or two keywords.
      final int required = all ? keywords.size() : Math.min(3, (keywords.size() + 1) / 2);
      // A keyword must start a word ("forecasts" matches "forecast"), not sit inside one
      // ("withdraw" must not match "draw").
      final List<Pattern> patterns =
          keywords.stream().map(w -> Pattern.compile("\\b" + Pattern.quote(w))).toList();
      result =
          prompt -> {
            // A blank prompt needs no check of its own: it contains no keyword.
            if (prompt == null) return false;
            final String lower = prompt.toLowerCase(Locale.ROOT);
            return patterns.stream().filter(p -> p.matcher(lower).find()).count() >= required;
          };
    }
    return result;
  }
}
