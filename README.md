# mcpclient — MCP Client Library

Reusable Spring Boot library for connecting to external MCP (Model Context Protocol) servers
as a **client**. Where `net.blantz:mcpserver` makes your application *serve* tools to an MCP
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
net.blantz:mcpclient:2.0.1-SNAPSHOT
```

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (LINE ≥ 0.95 AND BRANCH ≥ 0.95)
./gradlew publishAllPublicationsToForgejoRepository   # publish the snapshot (CI does this on master)
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
```

In the cluster workspace, build through the composite build instead (`cd ~/git/ai/cluster-build &&
./check-all.sh mcpclient`), which builds Ai-router against this library's source.

Javadoc is automatically expanded to `javadoc/` at the project root after every build.

## Key dependency notes

- **Java 27 bytecode target** — usable by any Java 27+ project.
- **`compileOnly` Spring / SLF4J / Jakarta annotations** — provided at runtime by any
  Spring Boot application; not pulled into consumer POMs as transitive dependencies.
- **`api` Jackson** — `jackson-databind` is part of the public API surface (`JsonNode`
  appears in `ToolDefinition`, `ToolExecutor`, and `ExternalMcpRegistry` signatures).
- **`api` LangChain4j MCP** — `langchain4j-mcp:1.24.1-beta34` is declared `api` because
  `McpClientSupport` wraps `McpClient` and exposes its results; consumers share the same
  LangChain4j types without needing a separate declaration.
- **`api 'net.blantz:mcp-api:1.0.1-SNAPSHOT'`** — the shared tool model (`ToolDefinition`,
  `ToolParameter`, `ToolExecutor`, `ToolErrors`, package `net.blantz.mcp.api`) comes from the
  framework-free `mcp-api` library. mcpclient and mcpserver do not depend on each other; both
  depend on mcp-api, so an application using both gets one copy of the types.

## Source layout

```
src/main/java/
└── net/blantz/mcpclient/            (ToolDefinition / ToolParameter / ToolExecutor come from mcp-api)
    ├── McpClientSupport.java       Connects to one MCP server (stdio or HTTP); calls listTools()
    │                               and executeAsContent(). Wraps a LangChain4j DefaultMcpClient
    │                               over StdioMcpTransport or StreamableHttpMcpTransport; rebuilds a
    │                               broken HTTP connection in maintainConnection().
    ├── ReconnectBackoff.java       backoff for maintainConnection(): 30 s, doubling, capped at 15 min
    ├── RemoteToolSchemas.java      package-private — ToolSpecification → ToolParameter list
    ├── StaleJars.java              deletes mcp-*.jar temp files left by earlier, killed JVMs
    ├── McpHttpProperties.java      @ConfigurationProperties("mcp.http") binding mcp.http.servers[*]
    ├── ExternalMcpRegistry.java    Spring @Component — scans classpath:/mcp/*.jar at startup,
    │                               launches each as a stdio subprocess, connects each configured
    │                               HTTP server, and aggregates ToolDefinitions
    └── McpClientAutoConfiguration  @AutoConfiguration — registers ExternalMcpRegistry as a bean
                                    when none is already present and enables McpHttpProperties;
                                    loaded via META-INF/spring/...AutoConfiguration.imports
```

## Standalone usage (without mcpserver)

Add the dependency to your Spring Boot application. Outside `~/git/ai/cluster-build` it comes from
the `ai` organization's Maven registry on Forgejo, which needs `forgejoMavenUser` and
`forgejoMavenToken` (a Forgejo token with package scope) in `~/.gradle/gradle.properties`; without
access, build it from source:

```groovy
repositories {
    maven {
        // the ai organization's Maven registry on Forgejo (private: reading needs a token too)
        url = 'http://synology.blantz.net:3000/api/packages/ai/maven'
        allowInsecureProtocol = true
        credentials {
            username = providers.gradleProperty('forgejoMavenUser').orNull
            password = providers.gradleProperty('forgejoMavenToken').orNull
        }
        content { includeGroup 'net.blantz' }
    }
    mavenCentral()
}

dependencies {
    implementation 'net.blantz:mcpclient:2.0.1-SNAPSHOT'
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
mcp.http.servers[0].url=http://mcp-host:8080
mcp.http.servers[0].timeout-seconds=30
mcp.http.servers[0].headers[0]=Authorization: Bearer ghp_xxx
```

The base `url` has `/mcp` appended automatically if absent. To connect a server
programmatically instead, `McpClientSupport.forHttp()` takes the base URL as a `String`
and per-request auth headers as a `List<String>` of `"Name: Value"` lines:

```java
McpClientSupport client = McpClientSupport.forHttp(
        "my-server",
        "http://mcp-host:8080",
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
| `mcp.http.servers[N].protocol-version` | _(auto-detect)_ | Pin the MCP protocol version, e.g. `2025-11-25` |
| `mcp.http.servers[N].keyword-match` | `any` | `all`: a tool matches a prompt only when it contains every significant word of the tool name |
| `mcp.http.health-check-interval-seconds` | `30` | How often each HTTP connection is checked and rebuilt if broken; `0` disables |
| `mcp.http.servers[N].headers[M]` | _(empty)_ | `Name: Value` auth headers sent on every request (e.g. `Authorization: Bearer <token>`, `X-API-Key: secret`). Blank/malformed entries ignored |

External HTTP MCP servers are bound by the `McpHttpProperties`
(`@ConfigurationProperties("mcp.http")`) class as an indexed list; any number can be
configured by index.

## Usage with mcpserver

mcpserver does not depend on mcpclient; declare both to serve your own tools and re-expose
external ones:

```groovy
dependencies {
    implementation 'net.blantz:mcpserver:2.1.1-SNAPSHOT'
    implementation 'net.blantz:mcpclient:2.0.1-SNAPSHOT'
}
```

Both use the same `net.blantz.mcp.api` types (`ToolDefinition`, `ToolParameter`, `ToolExecutor`)
from mcp-api, so there is no type mismatch when mixing tools from `ExternalMcpRegistry` with
internally defined tools.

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
                (args, key) -> { /* ... */ return result; })
                // needsNarration() defaults to false; override it in a ToolDefinition subclass
                // for structured results that an LLM should narrate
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
          │  http:  wraps LangChain4j DefaultMcpClient + StreamableHttpMcpTransport
          │  calls listTools() → converts ToolSpecification → ToolDefinition
          └─ calls executeTool() → tools/call → returns ArrayNode content blocks

      ToolDefinition / ToolParameter / ToolExecutor  [net.blantz.mcp.api, from mcp-api]
          The same types mcpserver uses; both libraries re-export mcp-api as `api`.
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
and SSE responses.

## Exploring the codebase

This project has an [Understand Anything](https://github.com/Egonex-AI/Understand-Anything)
knowledge graph checked into `.ua/`, mapping its architecture, layers, and a guided tour of the
source. To browse it, run:

```bash
npx https://github.com/Egonex-AI/Understand-Anything/releases/latest/download/understand-anything-viewer.tgz /path/to/mcpclient
```

This starts a local dashboard server and prints a one-time tokenized URL to open in your
browser (the token is generated fresh per run, so there's no fixed link to bookmark here).

## Licence

This library is licensed under the GNU Lesser General Public License, version 3 or later (LGPL-3.0-or-later). See [COPYING.LESSER](COPYING.LESSER), which adds to the GNU General Public License in [COPYING](COPYING).
