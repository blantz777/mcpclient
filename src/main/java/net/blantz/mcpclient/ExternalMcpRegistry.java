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
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.blantz.mcp.api.ToolDefinition;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * Spring-managed registry that auto-discovers external MCP servers and aggregates their tools as
 * {@link ToolDefinition} instances.
 *
 * <h2>Stdio auto-discovery</h2>
 *
 * On startup the registry scans the classpath for {@code /mcp/*.jar} resources. Each JAR found is
 * extracted to a temp file and launched as a subprocess via {@link McpClientSupport#forStdio}. The
 * server's tool list is fetched and each tool becomes a {@link ToolDefinition} with an auto-derived
 * prompt-detection predicate (see {@link McpClientSupport#predicateFromName}).
 *
 * <h2>HTTP clients</h2>
 *
 * Each server configured under {@code mcp.http.servers[*]} (see {@link McpHttpProperties}) is
 * connected during {@link #init()} via {@link McpClientSupport#forHttp}, including any per-server
 * auth headers. Each resulting client is appended to the clients list and its tools join the
 * aggregated list automatically.
 *
 * <p>HTTP connections are health-checked every {@code mcp.http.health-check-interval-seconds}
 * (default 30) via {@link McpClientSupport#maintainConnection()}, which rebuilds a broken
 * connection from scratch with exponential backoff. A server that was down at startup has its tools
 * registered once it first connects.
 *
 * <h2>Graceful degradation</h2>
 *
 * If a JAR fails to start, {@link McpClientSupport#isAvailable()} returns {@code false} and that
 * client's tools are omitted from the aggregated list. The rest of the application continues
 * operating normally.
 *
 * <h2>Configuration properties</h2>
 *
 * <ul>
 *   <li>{@code mcp.external.tool-timeout-seconds} (default: 90) — per-tool-call timeout
 *   <li>{@code mcp.external.startup-timeout-seconds} (default: 30) — how long a bundled stdio
 *       server's handshake step (protocol detection, then initialize) may take
 *   <li>{@code mcp.server.version} (default: 1.0.0) — version reported to MCP servers
 * </ul>
 */
@Component
public class ExternalMcpRegistry {

  /** Creates the registry; Spring populates {@code @Value} fields before {@link #init()} runs. */
  public ExternalMcpRegistry() {}

  private static final Logger log = LoggerFactory.getLogger(ExternalMcpRegistry.class);

  /** Default per-tool-call timeout; can be overridden in application properties. */
  @Value("${mcp.external.tool-timeout-seconds:90}")
  private int toolTimeoutSeconds;

  /** How long each handshake step of a bundled stdio server may take. */
  @Value("${mcp.external.startup-timeout-seconds:30}")
  private int startupTimeoutSeconds;

  /** Version reported to external MCP servers when this client acts as an MCP client. */
  @Value("${mcp.server.version:1.0.0}")
  private String clientVersion;

  // ── HTTP server config ────────────────────────────────────────────────────

  /**
   * The external HTTP MCP servers to connect to on startup, bound from {@code mcp.http.servers[*]}.
   * Empty by default. Injected by Spring; defaults to an empty instance for non-Spring (unit-test)
   * use. See {@link McpHttpProperties}.
   */
  // Reassigned by Spring field injection (via reflection), which PMD's static analysis can't see;
  // the initializer is only a fallback for non-Spring unit-test use, so it is not actually final.
  @SuppressWarnings("PMD.ImmutableField")
  @Autowired(required = false)
  private McpHttpProperties httpProperties = new McpHttpProperties();

  private final List<Runnable> toolsChangedListeners = new CopyOnWriteArrayList<>();
  private final List<McpClientSupport> clients = new ArrayList<>();
  // Appended to by the health-check thread when a server that was down at startup connects.
  private final List<ToolDefinition> allTools = new CopyOnWriteArrayList<>();

  private @Nullable ScheduledExecutorService healthChecker;

  /** Resolver used to scan the classpath — replaceable in tests via {@code ReflectionTestUtils}. */
  PathMatchingResourcePatternResolver resourceResolver = new PathMatchingResourcePatternResolver();

  /**
   * Scans the classpath for {@code /mcp/*.jar} resources, launches each as a stdio MCP subprocess,
   * and aggregates the resulting tool definitions.
   *
   * <p>Runs after Spring has injected all {@code @Value} fields.
   */
  @PostConstruct
  public void init() {
    discoverStdioClients(Duration.ofSeconds(toolTimeoutSeconds), clientVersion);
    for (final McpHttpProperties.Server server : httpProperties.getServers()) {
      if (!server.isEnabled()) {
        log.info("ExternalMcpRegistry: HTTP MCP server [{}] disabled — skipping", server.getName());
        continue;
      }
      final int timeoutSeconds =
          server.getTimeoutSeconds() != null ? server.getTimeoutSeconds() : toolTimeoutSeconds;
      connectHttpServer(
          server.getName(),
          server.getUrl(),
          Duration.ofSeconds(timeoutSeconds),
          server.getHeaders(),
          server.getProtocolVersion(),
          server.matchesAllKeywords());
    }
    startHealthChecks(httpProperties.getHealthCheckIntervalSeconds());
  }

  /**
   * Returns all tool definitions from all available external MCP clients. The list is built at
   * startup; tools of an HTTP server that was unreachable then are added when it first connects.
   *
   * @return combined list of {@link ToolDefinition} from all connected servers
   */
  public List<ToolDefinition> allToolDefinitions() {
    return List.copyOf(allTools);
  }

  /**
   * Returns an unmodifiable snapshot of all registered MCP clients.
   *
   * <p>Intended for health-check callers that need to probe each server individually. Each client
   * exposes {@link McpClientSupport#liveStatus()} for a synchronous round-trip check.
   *
   * @return snapshot of all clients; may be empty if no external JARs were found
   */
  public List<McpClientSupport> clients() {
    return List.copyOf(clients);
  }

  /**
   * Builds the prompt message for an external tool discovered by this registry.
   *
   * <p>Returns a tool-specific natural-language string that triggers the router's keyword-detection
   * predicate. Returns {@code null} for tools with no custom template; callers should fall back to
   * a generic default in that case.
   *
   * <p>TODO: This method contains application-specific tool name mappings and should be overridden
   * or replaced by the consuming application rather than hardcoded here.
   *
   * @param tool the external tool definition
   * @param args the argument values supplied by the user
   * @return a prompt message string, or {@code null} to use the generic default
   */
  public @Nullable String buildPromptMessage(final ToolDefinition tool, final JsonNode args) {
    // TODO: application-specific switch — move this logic to the consuming application
    return "get_weather_forecast".equals(tool.name())
        ? "Weather forecast for " + args.path("location").asText()
        : null;
  }

  /** Closes all MCP clients and terminates their subprocesses on Spring shutdown. */
  @PreDestroy
  public void closeAll() {
    if (healthChecker != null) {
      healthChecker.shutdownNow();
    }
    for (final McpClientSupport client : clients) {
      client.close();
    }
    log.info("ExternalMcpRegistry: all {} client(s) closed", clients.size());
  }

  // ── Private ───────────────────────────────────────────────────────────────

  /**
   * Creates a stdio {@link McpClientSupport} for the given server.
   *
   * <p>Extracted as a protected method so subclasses (or tests) can override client creation
   * without launching a real subprocess.
   *
   * @param name display name for the server
   * @param command subprocess command list
   * @param timeout per-tool-call timeout
   * @param clientVersion MCP handshake version string
   * @return a new {@link McpClientSupport} instance
   */
  protected McpClientSupport createStdioClient(
      final String name,
      final List<String> command,
      final Duration timeout,
      final String clientVersion) {
    return McpClientSupport.forStdio(
        name, command, timeout, clientVersion, Duration.ofSeconds(startupTimeoutSeconds));
  }

  /**
   * Creates an HTTP {@link McpClientSupport} for the given server.
   *
   * <p>Extracted as a protected method so subclasses (or tests) can override client creation
   * without making a real HTTP connection.
   *
   * @param name display name for the server
   * @param baseUrl base URL of the HTTP MCP server
   * @param timeout per-tool-call timeout
   * @param headers extra HTTP headers ({@code "Name: Value"} form) sent on every request, for
   *     servers requiring authentication; may be {@code null} or empty
   * @param protocolVersion MCP protocol version to pin, or {@code null} to auto-detect
   * @return a new {@link McpClientSupport} instance
   */
  protected McpClientSupport createHttpClient(
      final String name,
      final String baseUrl,
      final Duration timeout,
      final List<String> headers,
      final @Nullable String protocolVersion) {
    return McpClientSupport.forHttp(name, baseUrl, timeout, headers, protocolVersion);
  }

  /**
   * Starts the background health check for reconnectable (HTTP) clients, if there are any.
   *
   * @param intervalSeconds check interval; {@code 0} or less disables the check
   */
  void startHealthChecks(final int intervalSeconds) {
    if (intervalSeconds <= 0 || clients.stream().noneMatch(McpClientSupport::isReconnectable)) {
      return;
    }
    healthChecker =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              final Thread thread = new Thread(runnable, "mcp-http-health");
              thread.setDaemon(true);
              return thread;
            });
    // The health check runs until shutdown; its errors are caught inside the task.
    var _ =
        healthChecker.scheduleWithFixedDelay(
            this::maintainConnections, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    log.info("ExternalMcpRegistry: HTTP MCP health check every {}s", intervalSeconds);
  }

  /**
   * Runs one health-check pass over all reconnectable clients. Registers a server's tools the first
   * time it connects if it was unavailable at startup, and lists a connected server's tools again,
   * replacing them when they changed: a server that restarts with a new tool keeps its session (the
   * server recovers it), so it never looks reconnected (Ai-router#7). A listing that fails or comes
   * back empty leaves the known tools. Never throws, so the schedule keeps running.
   */
  void maintainConnections() {
    for (final McpClientSupport client : clients) {
      if (!client.isReconnectable()) {
        continue;
      }
      try {
        client.maintainConnection();
        relist(client);
      } catch (RuntimeException e) {
        log.warn(
            "ExternalMcpRegistry: [{}] health check error — {}", client.name(), e.getMessage());
      }
    }
  }

  /**
   * Registers a callback run after tools are added at runtime (a server that was unreachable at
   * startup connects), so a host can rebuild what it built from {@link #allToolDefinitions()}.
   *
   * @param listener runs on the health-check thread; its failures are logged and ignored
   */
  public void addToolsChangedListener(final Runnable listener) {
    toolsChangedListeners.add(listener);
  }

  private void fireToolsChanged() {
    for (final Runnable listener : toolsChangedListeners) {
      try {
        listener.run();
      } catch (RuntimeException e) {
        log.warn("ExternalMcpRegistry: tools-changed listener failed — {}", e.getMessage());
      }
    }
  }

  // A server's tools listed again; replaced (and listeners told) when they changed. Also registers
  // the tools of a server unreachable at startup once it connects. A server that is down, or a
  // listing that fails, lists none and changes nothing.
  private void relist(final McpClientSupport client) {
    final List<ToolDefinition> fresh = client.buildToolDefinitions();
    final List<ToolDefinition> known =
        allTools.stream().filter(t -> client.name().equals(t.source())).toList();
    if (fresh.isEmpty() || signature(fresh).equals(signature(known))) {
      return;
    }
    allTools.removeAll(known);
    allTools.addAll(fresh);
    log.info(
        "ExternalMcpRegistry: [{}] tools changed — {} tool(s) before, now {}: {}",
        client.name(),
        known.size(),
        fresh.size(),
        fresh.stream().map(ToolDefinition::name).toList());
    fireToolsChanged();
  }

  // What tells two tool lists apart: each tool's name, description and parameters, in name order.
  private static List<String> signature(final List<ToolDefinition> tools) {
    return tools.stream()
        .map(t -> t.name() + "\u0000" + t.description() + "\u0000" + t.parameters())
        .sorted()
        .toList();
  }

  /**
   * Scans {@code classpath:/mcp/*.jar}, extracts each to a temp file, and creates a {@link
   * McpClientSupport} per JAR via the stdio transport.
   *
   * @param timeout per-tool-call execution timeout
   * @param clientVersion version string reported to each server during handshake
   */
  private void discoverStdioClients(final Duration timeout, final String clientVersion) {
    Resource[] resources = new Resource[0];
    try {
      resources = resourceResolver.getResources("classpath:/mcp/*.jar");
    } catch (IOException e) {
      log.warn("ExternalMcpRegistry: could not scan /mcp/*.jar — {}", e.getMessage());
    }

    if (resources.length == 0) {
      log.info("ExternalMcpRegistry: no JARs found under classpath:/mcp/");
    } else {
      log.info("ExternalMcpRegistry: found {} MCP JAR(s) to connect", resources.length);

      for (final Resource resource : resources) {
        final String serverName = jarBaseName(resource);
        try {
          final Path jarPath = McpClientSupport.extractJar("/mcp/" + resource.getFilename());

          final McpClientSupport client =
              createStdioClient(
                  serverName, List.of("java", "-jar", jarPath.toString()), timeout, clientVersion);

          clients.add(client);

          if (client.isAvailable()) {
            final List<ToolDefinition> tools = client.buildToolDefinitions();
            allTools.addAll(tools);
            log.info(
                "ExternalMcpRegistry: [{}] registered {} tool(s): {}",
                serverName,
                tools.size(),
                tools.stream().map(ToolDefinition::name).toList());
          } else {
            log.warn("ExternalMcpRegistry: [{}] unavailable — tools not registered", serverName);
          }

        } catch (Exception e) {
          log.warn(
              "ExternalMcpRegistry: failed to initialise [{}] — {}", serverName, e.getMessage());
        }
      }

      log.info(
          "ExternalMcpRegistry: {} external tool(s) registered across {} server(s)",
          allTools.size(),
          clients.stream().filter(McpClientSupport::isAvailable).count());
    }
  }

  /**
   * Connects to the configured HTTP MCP server and registers its tools.
   *
   * @param name display name for log messages
   * @param baseUrl base URL of the HTTP MCP server
   * @param timeout per-tool-call timeout
   * @param headers extra HTTP headers ({@code "Name: Value"} form) sent on every request, for
   *     servers requiring authentication; may be {@code null} or empty
   * @param protocolVersion MCP protocol version to pin, or {@code null} to auto-detect
   * @param matchAllKeywords {@code keyword-match=all}: a tool matches a prompt only on every
   *     significant word of its name
   */
  private void connectHttpServer(
      final String name,
      final String baseUrl,
      final Duration timeout,
      final List<String> headers,
      final @Nullable String protocolVersion,
      final boolean matchAllKeywords) {
    if (baseUrl == null || baseUrl.isBlank()) {
      log.warn(
          "ExternalMcpRegistry: HTTP MCP server [{}] has a blank url — skipping (set"
              + " mcp.http.servers[N].url)",
          name);
      return;
    }
    log.info("ExternalMcpRegistry: connecting to HTTP MCP server [{}] at {}", name, baseUrl);
    final McpClientSupport client =
        createHttpClient(name, baseUrl, timeout, headers, protocolVersion);
    client.setMatchAllKeywords(matchAllKeywords);
    clients.add(client);
    if (client.isAvailable()) {
      final List<ToolDefinition> tools = client.buildToolDefinitions();
      allTools.addAll(tools);
      log.info(
          "ExternalMcpRegistry: [{}] registered {} tool(s): {}",
          name,
          tools.size(),
          tools.stream().map(ToolDefinition::name).toList());
    } else {
      log.warn("ExternalMcpRegistry: [{}] unavailable — tools not registered", name);
    }
  }

  /**
   * Derives a display name from the JAR filename by stripping the extension and any trailing
   * version segment (e.g. {@code "mcpsample-1.0.0.jar"} → {@code "mcpsample"}).
   *
   * @param resource the classpath resource representing the JAR file
   * @return the derived display name, or {@code "unknown"} if the filename is {@code null}
   */
  private static String jarBaseName(final Resource resource) {
    final String filename = resource.getFilename();
    final String result;
    if (filename == null) {
      result = "unknown";
    } else {
      result = filename.replaceAll("\\.jar$", "").replaceAll("-\\d+\\.\\d+.*$", "");
    }
    return result;
  }
}
