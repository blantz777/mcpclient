# mcpclient — MCP Client Library

Reusable Spring Boot library for connecting to external MCP (Model Context Protocol) servers
as a **client**. Where `com.lantz:mcpserver` makes your application *serve* tools to an MCP
host such as Claude Code, this library makes your application *consume* tools from external
MCP servers — discovering them at startup, calling them at runtime, and exposing them as
`ToolDefinition` instances that any `McpToolProvider` implementation can include in its
tool catalogue.

The typical use case is a routing application that has its own internal tools *and* wants
to expose tools from one or more out-of-process MCP servers (weather APIs, database
look-ups, code-execution sandboxes, etc.) through the same MCP endpoint. Instead of
hard-coding each external server's protocol, `ExternalMcpRegistry` handles the lifecycle
— extraction, subprocess launch, `initialize` handshake, `tools/list`, and graceful
shutdown — leaving the consuming application to only care about the resulting
`List<ToolDefinition>`.

## Artifact coordinates

```
com.lantz:mcpclient:1.0.0
```

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (LINE ≥ 0.95 AND BRANCH ≥ 0.95)
./gradlew publishToMavenLocal    # install com.lantz:mcpclient:1.0.0 to ~/.m2
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
```

Javadoc is automatically expanded to `javadoc/` at the project root after every build.

## Key dependency notes

- **Java 21 toolchain, Java 21 bytecode target** — usable by any Java 21+ project.
- **`compileOnly` Spring / SLF4J / Jakarta annotations** — provided at runtime by any
  Spring Boot application; not pulled into consumer POMs as transitive dependencies.
- **`api` Jackson** — `jackson-databind` is part of the public API surface (`JsonNode`
  appears in `ToolDefinition`, `ToolExecutor`, and `ExternalMcpRegistry` signatures).
- **`api` LangChain4j MCP** — `langchain4j-mcp:1.0.0-beta1` is declared `api` because
  `McpClientSupport` wraps `McpClient` and exposes its results; consumers share the same
  LangChain4j types without needing a separate declaration.
- **No dependency on `com.lantz:mcpserver`** — the shared pojo types (`ToolDefinition`,
  `ToolParameter`, `ToolExecutor`) are defined directly in this library under the
  `com.lantz.mcpserver.pojo` / `com.lantz.mcpserver` packages. A consuming application
  that also depends on `com.lantz:mcpserver ≥ 1.4.0` gets these types transitively from
  mcpserver, which itself depends on mcpclient — no duplication occurs.

## Source layout

```
src/main/java/
├── com/lantz/mcpserver/
│   ├── ToolExecutor.java           @FunctionalInterface — execute(JsonNode, String) throws Exception
│   └── pojo/
│       ├── ToolDefinition.java     Per-tool descriptor: name, description, parameters,
│       │                           hasTool predicate, executeTool executor
│       └── ToolParameter.java      name + description record; maps to one inputSchema property
│
└── com/lantz/mcpclient/
    ├── McpClientSupport.java       Connects to one MCP server (stdio or HTTP); calls listTools()
    │                               and executeAsContent(). For stdio it wraps a LangChain4j
    │                               DefaultMcpClient; for HTTP it wraps StreamableHttpMcpClient.
    ├── StreamableHttpMcpClient.java  package-private McpClient implementing the Streamable HTTP
    │                               transport: initialize handshake, POST /mcp JSON-RPC,
    │                               Mcp-Session-Id capture, "Name: Value" header parsing.
    ├── SseSupport.java             package-private — parses SSE (text/event-stream) frames into
    │                               the embedded JSON-RPC message.
    ├── McpJsonSchemaParser.java    package-private — converts an MCP tool inputSchema into a
    │                               LangChain4j ToolSpecification.
    ├── McpHttpProperties.java      @ConfigurationProperties("mcp.http") binding mcp.http.servers[*]
    ├── ExternalMcpRegistry.java    Spring @Component — scans classpath:/mcp/*.jar at startup,
    │                               launches each as a stdio subprocess, connects each configured
    │                               HTTP server, and aggregates ToolDefinitions
    └── McpClientAutoConfiguration  @AutoConfiguration — registers ExternalMcpRegistry as a bean
                                    when none is already present and enables McpHttpProperties;
                                    loaded via META-INF/spring/...AutoConfiguration.imports
```

## Standalone usage (without mcpserver)

Add the dependency and `mavenLocal()` to your Spring Boot application:

```groovy
repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation 'com.lantz:mcpclient:1.0.0'
}
```

Spring Boot auto-configuration registers `ExternalMcpRegistry` automatically. Drop any
MCP server JARs you want to expose under `src/main/resources/mcp/` — they will be extracted
and launched at startup.

**Accessing the registry directly:**

```java
@Autowired ExternalMcpRegistry registry;

// All tool definitions from all live external servers:
List<ToolDefinition> tools = registry.allToolDefinitions();

// Health snapshot — each client exposes liveStatus():
for (McpClientSupport client : registry.clients()) {
    String status = client.liveStatus();   // "OK" or error message
}
```

**Using discovered tools:**

Each `ToolDefinition` carries its own executor. Calling `executeTool()` sends the
`tools/call` request to the remote MCP server and returns the content-block `ArrayNode`
in MCP format:

```java
ToolDefinition tool = registry.allToolDefinitions().get(0);

// Check whether a user prompt triggers this tool:
boolean matches = tool.hasTool("What's the weather in Paris?");

// Check whether the result needs LLM narration before returning to the client:
boolean narrate = tool.needsNarration();

// Execute the tool (throws on timeout or remote error):
JsonNode args = new ObjectMapper().readTree("{\"location\":\"Paris\"}");
ArrayNode result = tool.executeTool(args, "session-key");
```

**Adding an HTTP-based MCP server:**

Configure HTTP MCP servers declaratively under `mcp.http.servers[*]` (bound by
`McpHttpProperties`); `ExternalMcpRegistry` connects each enabled entry at startup:

```properties
mcp.http.servers[0].name=mcpsample
mcp.http.servers[0].url=http://10.0.1.99:8080
mcp.http.servers[0].timeout-seconds=30
mcp.http.servers[0].headers[0]=Authorization: Bearer ghp_xxx
```

The base `url` has `/mcp` appended automatically if absent. To connect a server
programmatically instead, `McpClientSupport.forHttp()` takes the base URL as a `String`
and per-request auth headers as a `List<String>` of `"Name: Value"` lines:

```java
McpClientSupport client = McpClientSupport.forHttp(
        "my-server",
        "http://10.0.1.99:8080",
        Duration.ofSeconds(30),
        List.of("Authorization: Bearer ghp_xxx"));
// Register tools from the client into your own list...
```

**Tuning via application properties:**

| Property | Default | Description |
|---|---|---|
| `mcp.external.tool-timeout-seconds` | `90` | Per-tool-call timeout for all external tools |
| `mcp.server.version` | `1.0.0` | Version string reported during MCP `initialize` handshake |
| `mcp.http.servers[N].name` | `http-mcp-server` | Display name for logs / tool routing |
| `mcp.http.servers[N].url` | `""` (required) | Base URL, e.g. `http://host:8080`; `/mcp` is appended if absent. Blank entries are skipped |
| `mcp.http.servers[N].enabled` | `true` | Set `false` to skip this server without removing it |
| `mcp.http.servers[N].timeout-seconds` | _(inherits `mcp.external.tool-timeout-seconds`)_ | Per-server tool-call timeout override |
| `mcp.http.servers[N].headers[M]` | _(empty)_ | `Name: Value` auth headers sent on every request (e.g. `Authorization: Bearer <token>`, `X-API-Key: secret`). Blank/malformed entries ignored |

External HTTP MCP servers are bound by the `McpHttpProperties`
(`@ConfigurationProperties("mcp.http")`) class as an indexed list; any number can be
configured by index.

## Usage with mcpserver

`com.lantz:mcpserver ≥ 1.4.0` declares `mcpclient` as an `api` dependency, so adding
mcpserver to your application transitively provides mcpclient. You do **not** need a
separate `implementation 'com.lantz:mcpclient:1.0.0'` line.

```groovy
dependencies {
    implementation 'com.lantz:mcpserver:1.4.0'   // mcpclient comes transitively
}
```

The shared pojo types (`ToolDefinition`, `ToolParameter`, `ToolExecutor`) live in
mcpclient under the `com.lantz.mcpserver.pojo` / `com.lantz.mcpserver` packages.
mcpserver's `McpToolProvider` interface uses these same types, so there is no type
mismatch when mixing tools from `ExternalMcpRegistry` with internally defined tools.

**Wiring external tools into McpToolProvider:**

The most natural pattern is to implement `McpToolProvider.toolDefinitions()` so that it
combines the application's own internal tools with whatever `ExternalMcpRegistry`
discovered at startup:

```java
@Component
public class MyMcpTools implements McpToolProvider {

    private final List<ToolDefinition> tools;

    public MyMcpTools(ExternalMcpRegistry registry) {
        List<ToolDefinition> internal = List.of(
            ToolDefinition.of("my_tool", "Does something useful.",
                List.of(new ToolParameter("input", "The input value.")),
                prompt -> prompt.contains("something useful"),
                (args, key) -> { /* ... */ return result; },
                false)   // needsNarration — true if result is structured data requiring LLM narration
        );

        List<ToolDefinition> all = new ArrayList<>(internal);
        all.addAll(registry.allToolDefinitions());
        this.tools = Collections.unmodifiableList(all);
    }

    @Override
    public List<ToolDefinition> toolDefinitions() { return tools; }
}
```

`McpAutoConfiguration` (from mcpserver) wires `MyMcpTools` into `McpController`
automatically — no additional configuration needed.

**Handling prompt messages for external tools:**

`ExternalMcpRegistry.buildPromptMessage()` contains a placeholder switch for mapping
external tool names to natural-language slash-command messages. This logic is
application-specific and should be moved to the consuming application. See `TODO.md`.

## Architecture

```
mcpclient
  ├── ExternalMcpRegistry (@Component / @AutoConfiguration bean)
  │       │  scans classpath:/mcp/*.jar at startup → McpClientSupport.forStdio()
  │       │  connects each enabled mcp.http.servers[*] → McpClientSupport.forHttp()
  │       └─ aggregates List<ToolDefinition> from all live clients
  │
  └── McpClientSupport (one per external server)
          │  stdio: wraps LangChain4j DefaultMcpClient + StdioMcpTransport
          │  http:  wraps StreamableHttpMcpClient (+ SseSupport, McpJsonSchemaParser)
          │  calls listTools() → converts ToolSpecification → ToolDefinition
          └─ calls executeTool() → tools/call → returns ArrayNode content blocks

      ToolDefinition / ToolParameter / ToolExecutor  [com.lantz.mcpserver.pojo / .mcpserver]
          Shared with mcpserver ≥ 1.4.0 via transitive api dependency.
          Applications using only mcpclient get them directly from this library.
```

## Testing

```bash
./gradlew test                              # runs all unit tests
./gradlew jacocoTestCoverageVerification    # enforces LINE ≥ 0.95 AND BRANCH ≥ 0.95
```

Tests use Mockito and reflection to exercise all paths without launching real MCP
subprocesses. A minimal `src/test/resources/mcp/dummy.jar` stands in for a real MCP
server JAR so that classpath-scanning paths are exercised in CI. The HTTP transport is
tested against an in-process `com.sun.net.httpserver.HttpServer` covering both plain-JSON
and SSE responses. Current coverage is ≈ 0.963 line / 0.964 branch.

## Exploring the codebase

This project has an [Understand Anything](https://github.com/Egonex-AI/Understand-Anything)
knowledge graph checked into `.ua/`, mapping its architecture, layers, and a guided tour of the
source. To browse it, run:

```bash
npx https://github.com/Egonex-AI/Understand-Anything/releases/latest/download/understand-anything-viewer.tgz /path/to/mcpclient
```

This starts a local dashboard server and prints a one-time tokenized URL to open in your
browser (the token is generated fresh per run, so there's no fixed link to bookmark here).
