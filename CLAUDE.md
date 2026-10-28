# mcpclient — MCP Client Library

Reusable Spring Boot library for connecting to external MCP servers as a client.
Discovers MCP server JARs on the classpath at startup, launches them as subprocesses,
aggregates their tool definitions, and executes tool calls on behalf of the consuming
application.

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (LINE ≥ 0.95 AND BRANCH ≥ 0.95)
./gradlew publishToMavenLocal    # install com.lantz:mcpclient:1.0.0 to ~/.m2
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
```

The `check` task fails the build unless **LINE ≥ 0.95 AND BRANCH ≥ 0.95** (enforced by
`jacocoTestCoverageVerification` in `build.gradle`). Current actuals are ≈ 0.968 line / 0.971
branch.

Artifact coordinates: **`com.lantz:mcpclient:1.0.0`**

Javadoc is automatically expanded to `javadoc/` after every build.

## Key dependency notes

- **Java 21 toolchain, Java 21 bytecode target** — `compileOnly` Spring, SLF4J, Jakarta
  annotations. These are provided at runtime by any Spring Boot application.
- **`api` Jackson** — `jackson-databind` is part of the public API (`JsonNode` in executor
  signatures). Declared `api` so consumers get it transitively without a separate declaration.
- **`api` LangChain4j MCP** — `langchain4j-mcp:1.21.0-beta31` wraps `McpClient`;
  consumers share the same LangChain4j types transitively. MCP-related LangChain4j artifacts
  (`langchain4j-mcp`, `langchain4j-spring-boot-starter`, `langchain4j-ollama-spring-boot-starter`)
  stay on a separate beta version line from the main `langchain4j-bom` version — a plain
  `langchain4j-bom:1.21.0` import resolves `langchain4j-mcp` to `1.21.0-beta31` internally
  (`langchain4j.beta.version` in the BOM's own POM), so this project's directly-pinned
  `langchain4jVersion` must track that beta suffix, not the bom version, when upgrading.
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
    │                               forStdio() / forHttp(name, baseUrl, timeout, headers) factories
    │                               buildToolDefinitions() — calls listTools(), converts to ToolDefinition
    │                               executeAsContent() — calls tools/call, returns ArrayNode; a result
    │                               flagged isError (e.g. a tool-execution timeout, which
    │                               langchain4j-mcp 1.21 now reports this way) is returned as a
    │                               "Tool execution failed: …" text block, same wording as a thrown error;
    │                               logs any tool-result `_meta` (ToolExecutionResult.attributes(),
    │                               populated by langchain4j-mcp since 1.19.0) at INFO — observability
    │                               only, there is no channel to propagate it further
    │                               liveStatus() — synchronous round-trip health check ("up [...]"/"down")
    │                               extractJar(classpathPath) — extracts a bundled JAR to a temp file
    │                               (mcp-*.jar); the first call per JVM first deletes mcp-*.jar left in
    │                               java.io.tmpdir by killed/crashed earlier runs (StaleJars)
    │                               predicateFromName() — auto-derives hasTool keyword predicate
    ├── McpHttpProperties.java      @ConfigurationProperties("mcp.http") — binds mcp.http.servers[*]
    │                               (name, url, enabled, timeout-seconds, headers[]).
    ├── ExternalMcpRegistry.java    @Component — scans classpath:/mcp/*.jar at @PostConstruct,
    │                               launches each as stdio subprocess, then connects each enabled
    │                               mcp.http.servers[*] entry; aggregates tool definitions.
    │                               @PreDestroy closes all clients. Protected createStdioClient() /
    │                               createHttpClient() enable test subclassing without real processes.
    └── McpClientAutoConfiguration  @AutoConfiguration — @ConditionalOnMissingBean registers
                                    ExternalMcpRegistry and @EnableConfigurationProperties
                                    (McpHttpProperties); loaded via
                                    META-INF/spring/...AutoConfiguration.imports
```

Both transports are LangChain4j's own — `McpClientSupport` no longer hand-rolls any wire-protocol
code. `forStdio()` builds a `StdioMcpTransport` and `forHttp()` builds a `StreamableHttpMcpTransport`
(`dev.langchain4j.mcp.client.transport.*`); either is wrapped in a `DefaultMcpClient` that owns the
`initialize` handshake, protocol-version negotiation, `Mcp-Session-Id` handling, SSE parsing, and
inputSchema → `ToolSpecification` conversion. (An earlier version of this library implemented all of
that itself in now-deleted `StreamableHttpMcpClient`/`SseSupport`/`McpJsonSchemaParser` classes —
removed when LangChain4j's own MCP client became capable enough to replace them.)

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
    └── for each enabled mcp.http.servers[N]:
        createHttpClient(name, url, timeout, headers)   ← protected; override in tests
              └── McpClientSupport.forHttp(name, url, timeout, headers)
                      │  StreamableHttpMcpTransport + DefaultMcpClient (LangChain4j)
                      │  parseHeaders(headers) → extra auth headers on every request
                      │  initialize handshake → protocol-version auto-detect (see below)
                      └── buildToolDefinitions() → List<ToolDefinition>

ToolDefinition (per tool)
    name()             → MCP tool identifier
    description()      → LLM-readable description
    parameters()       → List<ToolParameter>
    needsNarration()   → boolean — true if result should be narrated by an LLM; false to pass through verbatim
    hasTool(prompt)    → Predicate<String>   (auto-derived from tool name keywords)
    executeTool(args, memoryKey) → ArrayNode   (delegates to McpClientSupport.executeAsContent)
```

## MCP protocol version compatibility

This library's servers (`mcpsample`, `git-agent`, anything built on `com.lantz:mcpserver`) all
implement MCP protocol revision **2024-11-05** (see `mcpserver`'s own CLAUDE.md). Since
langchain4j-mcp 1.19.0, `DefaultMcpClient` defaults to a "modern-first" auto-detect: it probes with
a `server/discover` call (2026-07-28 spec), and on any non-modern-specific error code falls back to
a fixed legacy `initialize` at protocol version `"2025-11-25"` — it does **not** auto-detect all the
way down to `2024-11-05` (a `PROTOCOL_VERSION_LEGACY_OLD` constant exists but is only used when
`.protocolVersion("2024-11-05")` is set explicitly).

This still works against our 2024-11-05 servers: `McpService`'s dispatch table returns the standard
JSON-RPC `-32601` ("method not found") for unrecognized methods like `server/discover`, which is
not one of langchain4j-mcp's modern-error codes (`-32020/-32021/-32022`), so the client correctly
falls back to legacy `initialize`. The legacy path sends `protocolVersion: "2025-11-25"` but never
validates the server's response against it — it just parses `capabilities` and proceeds — so the
mismatch with our server's declared `"2024-11-05"` is silently tolerated. Verified with a live
round-trip smoke test (both `forStdio` and `forHttp`, against `mcpsample`) after the 1.19.0 upgrade;
no explicit `.protocolVersion(...)` pin was needed. If a future langchain4j-mcp release tightens
this validation, pin `.protocolVersion("2025-11-25")` (or `"2024-11-05"`, which routes through the
same legacy path) in `McpClientSupport.forStdio`/`forHttp` to skip the auto-detect probe entirely.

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

- **No real subprocesses** — `ExternalMcpRegistry.createStdioClient()` and
  `createHttpClient()` are `protected` so tests subclass the registry and return a mock
  `McpClientSupport` instead of launching a JAR or opening a real socket.
- **HTTP transport against a real local server** — `McpClientSupportHttpTest` stands up an
  in-process `com.sun.net.httpserver.HttpServer` to exercise `McpClientSupport.forHttp()` end to
  end through LangChain4j's own `StreamableHttpMcpTransport` + `DefaultMcpClient` (both plain-JSON
  and SSE responses, session id, auth headers, error paths).
- **`ReflectionTestUtils`** — used to inject `@Value` fields (`toolTimeoutSeconds`,
  `clientVersion`) and the `resourceResolver` into the registry without starting a Spring
  context.
- **`src/test/resources/mcp/dummy.jar`** — a minimal ZIP (22-byte end-of-central-directory
  record) on the test classpath so that classpath-scanning paths are exercised without a
  real JAR.
- **Reflection** — `McpClientSupport`'s package-private constructor is accessed via
  `getDeclaredConstructor(...).setAccessible(true)` to build available/unavailable
  instances for testing without going through the full stdio handshake.
- **Coverage gate** — Jacoco `jacocoTestCoverageVerification` enforces **LINE ≥ 0.95 AND
  BRANCH ≥ 0.95**, wired into the `check` task. Current actuals ≈ 0.968 line / 0.971 branch.

## Rebuilding after changes

If `ToolDefinition`, `ToolParameter`, `ToolExecutor`, `McpClientSupport`, or
`ExternalMcpRegistry` change, republish before rebuilding any dependent project:

```bash
cd ~/git/mcpclient && ./gradlew publishToMavenLocal
cd ~/git/mcpserver  && ./gradlew publishToMavenLocal   # mcpserver declares mcpclient as api
```

Both must be published before building `Ai-router`, which depends on `mcpserver:1.6.0`
(which transitively provides mcpclient).

## Open items

See `TODO.md` for known work items, in particular moving the application-specific
`buildPromptMessage` switch out of `ExternalMcpRegistry` and into the consuming
application (`ClusterConfig` in Ai-router).
