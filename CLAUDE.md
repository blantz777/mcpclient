# mcpclient — MCP Client Library

Reusable Spring Boot library for connecting to external MCP servers as a client.
Discovers MCP server JARs on the classpath at startup, launches them as subprocesses,
aggregates their tool definitions, and executes tool calls on behalf of the consuming
application.

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (LINE ≥ 0.95 AND BRANCH ≥ 0.95)
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
./gradlew publishAllPublicationsToForgejoRepository   # publish the snapshot by hand (CI does it on master)
```

Inside the cluster, build through the composite build: `cd ~/git/ai/cluster-build && ./check-all.sh
mcpclient` checks this library and Ai-router (its only consumer) against source. A standalone
build resolves `net.blantz:mcp-api` from the Forgejo Maven registry declared in `build.gradle`
(credentials `forgejoMavenUser` / `forgejoMavenToken` in `~/.gradle/gradle.properties`).

The `check` task fails the build unless **LINE ≥ 0.95 AND BRANCH ≥ 0.95** (enforced by
`jacocoTestCoverageVerification` in `build.gradle`).

Artifact coordinates: **`net.blantz:mcpclient:2.0.1-SNAPSHOT`**

Javadoc is automatically expanded to `javadoc/` after every build.

## Key dependency notes

- **Java 27 bytecode target** — `compileOnly` Spring, SLF4J, Jakarta
  annotations. These are provided at runtime by any Spring Boot application.
- **`api` Jackson** — `jackson-databind` is part of the public API (`JsonNode` in executor
  signatures). Declared `api` so consumers get it transitively without a separate declaration.
- **`api` LangChain4j MCP** — `langchain4j-mcp:1.24.1-beta34` wraps `McpClient`;
  consumers share the same LangChain4j types transitively. MCP-related LangChain4j artifacts
  (`langchain4j-mcp`, `langchain4j-spring-boot-starter`, `langchain4j-ollama-spring-boot-starter`)
  stay on a separate beta version line from the main `langchain4j-bom` version — a plain
  `langchain4j-bom:1.24.1` import resolves `langchain4j-mcp` to `1.24.1-beta34` internally
  (`langchain4j.beta.version` in the BOM's own POM), so this project's directly-pinned
  `langchain4jVersion` must track that beta suffix, not the bom version, when upgrading.
- **`api 'net.blantz:mcp-api:1.0.1-SNAPSHOT'`** — the shared tool model (`ToolDefinition`,
  `ToolParameter`, `ToolExecutor`, `ToolErrors`, package `net.blantz.mcp.api`) lives in the
  framework-free `mcp-api` library and is re-exported as `api`. mcpclient and mcpserver are
  independent of each other; both depend on mcp-api, so a consumer using both gets one copy of
  the types.

## Source layout

```
src/main/java/
└── net/blantz/mcpclient/            (ToolDefinition / ToolParameter / ToolExecutor come from mcp-api)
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
    │                               maintainConnection() — HTTP health check; rebuilds a broken client
    │                               (ExternalMcpRegistry.addToolsChangedListener: told when a server
    │                               unreachable at startup connects and its tools are registered)
    ├── McpClients.java             stateless helpers: stdio startup-timeout default, rootMessage()
    ├── ReconnectBackoff.java       backoff for maintainConnection(): 30 s, doubling, capped at 15 min
    ├── RemoteToolSchemas.java      ToolSpecification → ToolParameter list (required → optional flag)
    ├── StaleJars.java              once per JVM, deletes mcp-*.jar left in java.io.tmpdir
    ├── McpHttpProperties.java      @ConfigurationProperties("mcp.http") — binds mcp.http.servers[*]
    │                               (name, url, enabled, timeout-seconds, protocol-version, keyword-match, headers[])
    │                               and health-check-interval-seconds (default 30).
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
inputSchema → `ToolSpecification` conversion.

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

**Keyword predicate.** `predicateFromName` splits the tool name on `_`, drops words of ≤ 2
characters and `SKIP_WORDS` (get, set, list, fetch, articles, prepositions, `with`, `and`, `into`),
and matches each remaining word at a word start. By default a name with 1–2 keywords matches on any
one, and a longer name on a majority (capped at 3). `mcp.http.servers[N].keyword-match=all`
(`McpClientSupport.setMatchAllKeywords`) requires every keyword instead — for servers whose tool
names are built from common words (git-agent's `create_app`, `review_file`, `generate_with_plan`).

## MCP protocol version compatibility

The servers this library talks to in the cluster (`mcpsample`, `git-agent`, Ai-router — anything
built on `net.blantz:mcpserver`) run on the official MCP Java SDK and negotiate 2025-03-26,
2025-06-18 and 2025-11-25 over HTTP (stdio additionally 2024-11-05); see `mcpserver`'s CLAUDE.md.

`DefaultMcpClient` (langchain4j-mcp) defaults to a "modern-first" auto-detect: it probes with a
`server/discover` call, and on any error code other than its modern-specific ones
(`-32020/-32021/-32022`) falls back to a legacy `initialize` at protocol version `"2025-11-25"`.
A method-not-found reply to `server/discover` therefore lands on `initialize` 2025-11-25, which our
servers support. `mcp.http.servers[N].protocol-version` (passed to `McpClientSupport.forHttp`)
pins the version `initialize` carries; a blank value means auto-detect. Pinning does not skip the
probe: with langchain4j-mcp 1.24.1-beta34 a pinned client still sends `server/discover` first
(`McpClientSupportHttpTest`'s recording server shows it). `McpHttpIntegrationTest` in mcpserver exercises both the auto-detect and pinned paths
with LangChain4j's `DefaultMcpClient`, the client this library wraps.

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
using `spring.main.web-application-type=none` (i.e. built with `net.blantz:mcpserver`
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
| `mcp.http.servers[N].protocol-version` | _(auto-detect)_ | Pin the MCP protocol version, e.g. `2025-11-25` |
| `mcp.http.servers[N].keyword-match` | `any` | `all`: a tool matches a prompt only when it contains every significant word of the tool name |
| `mcp.http.health-check-interval-seconds` | `30` | How often each HTTP connection is checked and rebuilt if broken, and its tools listed again (replaced, with the tools-changed listeners told, when they differ; Ai-router#7); `0` disables |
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
  BRANCH ≥ 0.95**, wired into the `check` task.
- **Mutation testing** — PIT (`./gradlew pitest`, run weekly by cluster-build's mutation job, never
  in `check`) is at 100% (2026-12-02), and the target is 100%: a change should come with tests that
  kill its mutants. PIT/JDK 27 sometimes crashes a minion on a "removed conditional" mutant
  (`ClassFormatError` in `HotSwapAgent`); PIT reports those as RUN_ERROR and counts them detected.
  `avoidCallsTo` adds `java.io.File` to PIT's logging defaults (only `extractJar`'s `deleteOnExit`).

## Rebuilding after changes

Ai-router (`net.blantz:mcpclient:2.0.1-SNAPSHOT`) is the only consumer. After a change, run
`cd ~/git/ai/cluster-build && ./check-all.sh mcpclient`: the composite build substitutes this
library's source into Ai-router, so nothing needs publishing first. A standalone
Ai-router build gets the snapshot CI publishes to the Forgejo Maven registry after a passing push
to master. The tool model
(`ToolDefinition`, `ToolParameter`, `ToolExecutor`) is in mcp-api: `./check-all.sh mcp-api`.

## History

How the transports, protocol handling and tool model got here: `documentation/HISTORY.md`.

## Open items

See `TODO.md` for known work items, in particular moving the application-specific
`buildPromptMessage` switch out of `ExternalMcpRegistry` and into the consuming
application (`ClusterConfig` in Ai-router).

## Licence headers

Every new file carries the licence notice (cluster-build#55; the rule is in `~/git/ai/CLAUDE.md`,
"Licence headers on every new file"). Java: Spotless adds it on compile. Shell, Python, JavaScript
and TypeScript: add `# SPDX-License-Identifier: LGPL-3.0-or-later` and
`# Copyright (C) 2026 Brian Lantz` (`//` in JS/TS) after any `#!` line, or run
`python3 ../cluster-build/ops/lint/licence_headers.py apply .`. CI's lint fails a push without them.
