# mcpclient — MCP Client Library

Reusable Spring Boot library for connecting to external MCP servers as a client.
Discovers MCP server JARs on the classpath at startup, launches them as subprocesses,
aggregates their tool definitions, and executes tool calls on behalf of the consuming
application.

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (≥ 95%)
./gradlew publishToMavenLocal    # install com.lantz:mcpclient:1.0.0 to ~/.m2
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
```

Artifact coordinates: **`com.lantz:mcpclient:1.0.0`**

Javadoc is automatically expanded to `javadoc/` after every build.

## Key dependency notes

- **Java 21 toolchain, Java 21 bytecode target** — `compileOnly` Spring, SLF4J, Jakarta
  annotations. These are provided at runtime by any Spring Boot application.
- **`api` Jackson** — `jackson-databind` is part of the public API (`JsonNode` in executor
  signatures). Declared `api` so consumers get it transitively without a separate declaration.
- **`api` LangChain4j MCP** — `langchain4j-mcp:1.0.0-beta1` wraps `McpClient`;
  consumers share the same LangChain4j types transitively.
- **No dependency on `com.lantz:mcpserver`** — the pojo types (`ToolDefinition`,
  `ToolParameter`, `ToolExecutor`) are owned here. `com.lantz:mcpserver ≥ 1.4.0`
  declares this library as `api`, making mcpclient a transitive dependency of mcpserver.
  Consumers using both get one copy of the types; consumers using only mcpclient are
  not forced to pull in mcpserver.

## Source layout

```
src/main/java/
├── com/lantz/mcpserver/
│   ├── ToolExecutor.java           @FunctionalInterface — execute(JsonNode, String) throws Exception
│   └── pojo/
│       ├── ToolDefinition.java     name, description, parameters, needsNarration flag, hasTool predicate, executeTool
│       └── ToolParameter.java      name + description record
│
└── com/lantz/mcpclient/
    ├── McpClientSupport.java       One connection to one MCP server (stdio or HTTP transport)
    │                               forStdio() / forHttp() static factories
    │                               buildToolDefinitions() — calls listTools(), converts to ToolDefinition
    │                               executeAsContent() — calls tools/call, returns ArrayNode
    │                               liveStatus() — synchronous round-trip health check
    │                               extractJar(classpathPath) — extracts a bundled JAR to a temp file
    ├── ExternalMcpRegistry.java    @Component — scans classpath:/mcp/*.jar at @PostConstruct,
    │                               launches each as stdio subprocess, aggregates tool definitions.
    │                               @PreDestroy closes all clients. Protected createStdioClient()
    │                               enables test subclassing without launching real processes.
    └── McpClientAutoConfiguration  @AutoConfiguration — @ConditionalOnMissingBean registers
                                    ExternalMcpRegistry; loaded via
                                    META-INF/spring/...AutoConfiguration.imports
```

## Architecture

```
McpClientAutoConfiguration
    └── @Bean ExternalMcpRegistry   (if no other bean present)

ExternalMcpRegistry (@PostConstruct init)
    │  resourceResolver.getResources("classpath:/mcp/*.jar")
    │  McpClientSupport.extractJar(classpathPath) → temp file
    ├── createStdioClient(name, cmd, timeout, version)   ← protected; override in tests
    │       │
    │       └── McpClientSupport.forStdio(...)
    │               │  StdioMcpTransport + DefaultMcpClient (LangChain4j)
    │               │  initialize handshake → isAvailable()
    │               └── buildToolDefinitions() → List<ToolDefinition>
    │
    └── createHttpClient(name, url, timeout, headers)   [if mcp.http.server.enabled=true]
              │    ← protected; override in tests
              └── McpClientSupport.forHttp(name, url, timeout, headers)
                      │  StreamableHttpMcpClient (custom HTTP/1.1 JSON-RPC impl)
                      │  parseHeaders(headers) → extra auth headers on every request
                      │  POST /mcp initialize → Mcp-Session-Id header
                      │  POST /mcp tools/list → ToolSpecification list
                      └── buildToolDefinitions() → List<ToolDefinition>

ToolDefinition (per tool)
    name()             → MCP tool identifier
    description()      → LLM-readable description
    parameters()       → List<ToolParameter>
    needsNarration()   → boolean — true if result should be narrated by an LLM; false to pass through verbatim
    hasTool(prompt)    → Predicate<String>   (auto-derived from tool name keywords)
    executeTool(args, memoryKey) → ArrayNode   (delegates to McpClientSupport.executeAsContent)
```

## Bundling MCP server JARs

Place JARs under `src/main/resources/mcp/` in the consuming application. They are
included in the application JAR and scanned automatically at startup:

```
src/main/resources/
└── mcp/
    ├── weather-server-1.0.0.jar
    └── database-server-2.1.0.jar
```

Each JAR must be a runnable Spring Boot application implementing `McpToolProvider` and
using `spring.main.web-application-type=none` (i.e. built with `com.lantz:mcpserver`
and the stdio transport). The registry derives a display name by stripping the version
suffix: `weather-server-1.0.0.jar` → `weather-server`.

## Configuration properties

| Property | Default | Description |
|---|---|---|
| `mcp.external.tool-timeout-seconds` | `90` | Per-tool-call timeout for all transports |
| `mcp.server.version` | `1.0.0` | Version string sent during `initialize` handshake |
| `mcp.http.servers[N].name` | `http-mcp-server` | Display name for log messages / tool routing |
| `mcp.http.servers[N].url` | _(required)_ | Base URL, e.g. `http://host:8080`; `/mcp` is appended |
| `mcp.http.servers[N].enabled` | `true` | Set to `false` to skip this server without removing it |
| `mcp.http.servers[N].timeout-seconds` | _(inherits tool-timeout-seconds)_ | Per-tool-call timeout override |
| `mcp.http.servers[N].headers[M]` | _(empty)_ | `Name: Value` auth headers sent on every request (e.g. `X-API-Key: secret`, `Authorization: Bearer <token>`). Blank/malformed entries ignored |

Any number of HTTP MCP servers can be configured by index. Example:

```properties
mcp.http.servers[0].name=github
mcp.http.servers[0].url=https://api.githubcopilot.com
mcp.http.servers[0].headers[0]=Authorization: Bearer ghp_xxx

mcp.http.servers[1].name=mcpsample
mcp.http.servers[1].url=http://localhost:8090
mcp.http.servers[1].headers[0]=X-API-Key: my-secret-key
```

## Testing approach

- **No real subprocesses** — `ExternalMcpRegistry.createStdioClient()` is `protected`
  so tests subclass the registry and return a mock `McpClientSupport` instead of
  launching a JAR.
- **`ReflectionTestUtils`** — used to inject `@Value` fields (`toolTimeoutSeconds`,
  `clientVersion`) and the `resourceResolver` into the registry without starting a Spring
  context.
- **`src/test/resources/mcp/dummy.jar`** — a minimal ZIP (22-byte end-of-central-directory
  record) on the test classpath so that classpath-scanning paths are exercised without a
  real JAR.
- **Reflection** — `McpClientSupport`'s package-private constructor is accessed via
  `getDeclaredConstructor(...).setAccessible(true)` to build available/unavailable
  instances for testing without going through the full stdio handshake.
- **Coverage target** — Jacoco ≥ 95% instruction coverage; enforced by `check` task.

## Rebuilding after changes

If `ToolDefinition`, `ToolParameter`, `ToolExecutor`, `McpClientSupport`, or
`ExternalMcpRegistry` change, republish before rebuilding any dependent project:

```bash
cd ~/git/mcpclient && ./gradlew publishToMavenLocal
cd ~/git/mcpserver  && ./gradlew publishToMavenLocal   # mcpserver declares mcpclient as api
```

Both must be published before building `Ai-router`, which depends on `mcpserver:1.4.0`
(which transitively provides mcpclient).

## Open items

See `TODO.md` for known work items, in particular moving the application-specific
`buildPromptMessage` switch out of `ExternalMcpRegistry` and into the consuming
application (`ClusterConfig` in Ai-router).
