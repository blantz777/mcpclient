package com.lantz.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.lantz.mcpserver.pojo.ToolDefinition;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Spring-managed registry that auto-discovers external MCP servers and aggregates
 * their tools as {@link ToolDefinition} instances.
 *
 * <h2>Stdio auto-discovery</h2>
 * On startup the registry scans the classpath for {@code /mcp/*.jar} resources.
 * Each JAR found is extracted to a temp file and launched as a subprocess via
 * {@link McpClientSupport#forStdio}. The server's tool list is fetched and each
 * tool becomes a {@link ToolDefinition} with an auto-derived prompt-detection
 * predicate (see {@link McpClientSupport#predicateFromName}).
 *
 * <h2>HTTP clients (future)</h2>
 * To add an HTTP-based MCP server, inject properties and call
 * {@link McpClientSupport#forHttp} during {@link #init()}. The resulting client
 * is appended to the clients list and its tools join the aggregated list
 * automatically.
 *
 * <h2>Graceful degradation</h2>
 * If a JAR fails to start, {@link McpClientSupport#isAvailable()} returns
 * {@code false} and that client's tools are omitted from the aggregated list.
 * The rest of the application continues operating normally.
 *
 * <h2>Configuration properties</h2>
 * <ul>
 *   <li>{@code mcp.external.tool-timeout-seconds} (default: 90) — per-tool-call timeout</li>
 *   <li>{@code mcp.server.version} (default: 1.0.0) — version reported to MCP servers</li>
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

    /** Version reported to external MCP servers when this client acts as an MCP client. */
    @Value("${mcp.server.version:1.0.0}")
    private String clientVersion;

    private final List<McpClientSupport> clients  = new ArrayList<>();
    private final List<ToolDefinition>   allTools = new ArrayList<>();

    /** Resolver used to scan the classpath — replaceable in tests via {@code ReflectionTestUtils}. */
    PathMatchingResourcePatternResolver resourceResolver = new PathMatchingResourcePatternResolver();

    /**
     * Scans the classpath for {@code /mcp/*.jar} resources, launches each as a
     * stdio MCP subprocess, and aggregates the resulting tool definitions.
     *
     * <p>Runs after Spring has injected all {@code @Value} fields.</p>
     */
    @PostConstruct
    public void init() {
        discoverStdioClients(Duration.ofSeconds(toolTimeoutSeconds), clientVersion);
    }

    /**
     * Returns all tool definitions from all available external MCP clients.
     * The list is built once at startup and is immutable thereafter.
     *
     * @return combined list of {@link ToolDefinition} from all connected servers
     */
    public List<ToolDefinition> allToolDefinitions() {
        return List.copyOf(allTools);
    }

    /**
     * Returns an unmodifiable snapshot of all registered MCP clients.
     *
     * <p>Intended for health-check callers that need to probe each server individually.
     * Each client exposes {@link McpClientSupport#liveStatus()} for a synchronous
     * round-trip check.</p>
     *
     * @return snapshot of all clients; may be empty if no external JARs were found
     */
    public List<McpClientSupport> clients() {
        return List.copyOf(clients);
    }

    /**
     * Builds the prompt message for an external tool discovered by this registry.
     *
     * <p>Returns a tool-specific natural-language string that triggers the router's
     * keyword-detection predicate. Returns {@code null} for tools with no custom
     * template; callers should fall back to a generic default in that case.</p>
     *
     * <p>TODO: This method contains application-specific tool name mappings and should
     * be overridden or replaced by the consuming application rather than hardcoded here.</p>
     *
     * @param tool the external tool definition
     * @param args the argument values supplied by the user
     * @return a prompt message string, or {@code null} to use the generic default
     */
    public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
        // TODO: application-specific switch — move this logic to the consuming application
        return switch (tool.name()) {
            case "get_weather_forecast" ->
                    "Weather forecast for " + args.path("location").asText();
            default -> null;
        };
    }

    /** Closes all MCP clients and terminates their subprocesses on Spring shutdown. */
    @PreDestroy
    public void closeAll() {
        for (McpClientSupport client : clients) {
            client.close();
        }
        log.info("ExternalMcpRegistry: all {} client(s) closed", clients.size());
    }

    // ── Private ───────────────────────────────────────────────────────────────

    /**
     * Creates a stdio {@link McpClientSupport} for the given server.
     *
     * <p>Extracted as a protected method so subclasses (or tests) can override client
     * creation without launching a real subprocess.</p>
     *
     * @param name          display name for the server
     * @param command       subprocess command list
     * @param timeout       per-tool-call timeout
     * @param clientVersion MCP handshake version string
     * @return a new {@link McpClientSupport} instance
     */
    protected McpClientSupport createStdioClient(String name, List<String> command,
                                                  Duration timeout, String clientVersion) {
        return McpClientSupport.forStdio(name, command, timeout, clientVersion);
    }

    /**
     * Scans {@code classpath:/mcp/*.jar}, extracts each to a temp file, and
     * creates a {@link McpClientSupport} per JAR via the stdio transport.
     *
     * @param timeout       per-tool-call execution timeout
     * @param clientVersion version string reported to each server during handshake
     */
    private void discoverStdioClients(Duration timeout, String clientVersion) {
        Resource[] resources;
        try {
            resources = resourceResolver.getResources("classpath:/mcp/*.jar");
        } catch (IOException e) {
            log.warn("ExternalMcpRegistry: could not scan /mcp/*.jar — {}", e.getMessage());
            return;
        }

        if (resources.length == 0) {
            log.info("ExternalMcpRegistry: no JARs found under classpath:/mcp/");
            return;
        }

        log.info("ExternalMcpRegistry: found {} MCP JAR(s) to connect", resources.length);

        for (Resource resource : resources) {
            String serverName = jarBaseName(resource);
            try {
                Path jarPath = McpClientSupport.extractJar("/mcp/" + resource.getFilename());

                McpClientSupport client = createStdioClient(
                        serverName,
                        List.of("java", "-jar", jarPath.toString()),
                        timeout,
                        clientVersion);

                clients.add(client);

                if (client.isAvailable()) {
                    List<ToolDefinition> tools = client.buildToolDefinitions();
                    allTools.addAll(tools);
                    log.info("ExternalMcpRegistry: [{}] registered {} tool(s): {}",
                            serverName, tools.size(),
                            tools.stream().map(ToolDefinition::name).toList());
                } else {
                    log.warn("ExternalMcpRegistry: [{}] unavailable — tools not registered",
                            serverName);
                }

            } catch (Exception e) {
                log.warn("ExternalMcpRegistry: failed to initialise [{}] — {}",
                        serverName, e.getMessage());
            }
        }

        log.info("ExternalMcpRegistry: {} external tool(s) registered across {} server(s)",
                allTools.size(), clients.stream().filter(McpClientSupport::isAvailable).count());
    }

    /**
     * Derives a display name from the JAR filename by stripping the extension and
     * any trailing version segment (e.g. {@code "mcpsample-1.0.0.jar"} → {@code "mcpsample"}).
     *
     * @param resource the classpath resource representing the JAR file
     * @return the derived display name, or {@code "unknown"} if the filename is {@code null}
     */
    private static String jarBaseName(Resource resource) {
        String filename = resource.getFilename();
        if (filename == null) return "unknown";
        String base = filename.replaceAll("\\.jar$", "");
        return base.replaceAll("-\\d+\\.\\d+.*$", "");
    }
}
