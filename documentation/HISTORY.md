# mcpclient — history

Notes moved out of `CLAUDE.md` that explain how the library got to its current shape. Newest
first within each topic.

## Transports

- **LangChain4j owns both transports.** `forStdio()` builds a `StdioMcpTransport` and `forHttp()`
  a `StreamableHttpMcpTransport`, each wrapped in a `DefaultMcpClient`. An earlier version of this
  library implemented the Streamable HTTP client, SSE parsing and inputSchema conversion itself in
  `StreamableHttpMcpClient` / `SseSupport` / `McpJsonSchemaParser`; those classes were deleted when
  LangChain4j's own MCP client became capable enough to replace them.

## MCP protocol version compatibility

- **Servers moved to the official MCP Java SDK.** mcpserver 2.1.0 negotiates 2025-03-26 /
  2025-06-18 / 2025-11-25 over HTTP (stdio also 2024-11-05), so the client's legacy `initialize`
  at 2025-11-25 is now a version the servers actually support.
- **langchain4j-mcp 1.19.0 upgrade (servers still on 2024-11-05).** Since 1.19.0 `DefaultMcpClient`
  defaults to a "modern-first" auto-detect: it probes with `server/discover` (2026-07-28 spec) and,
  on any error code other than its modern-specific ones (`-32020/-32021/-32022`), falls back to a
  fixed legacy `initialize` at `"2025-11-25"`. It does not auto-detect down to `2024-11-05` (a
  `PROTOCOL_VERSION_LEGACY_OLD` constant exists but is only used when `.protocolVersion("2024-11-05")`
  is set explicitly). This still worked against the then home-grown 2024-11-05 servers:
  `McpService`'s dispatch table answered `server/discover` with JSON-RPC `-32601` (method not
  found), so the client fell back to legacy `initialize`; that path sent `protocolVersion:
  "2025-11-25"` but never validated the server's answer, so the mismatch was silently tolerated.
  Verified with a live round-trip smoke test (both `forStdio` and `forHttp`, against `mcpsample`)
  after the upgrade; no explicit pin was needed.

## Tool model

- **Moved to mcp-api.** `ToolDefinition`, `ToolParameter` and `ToolExecutor` used to live in this
  library (packages `net.blantz.mcpserver` / `net.blantz.mcpserver.pojo`), and mcpserver ≥ 1.4.0
  declared mcpclient as `api` to get them. They now live in `net.blantz:mcp-api` (`net.blantz.mcp.api`);
  since mcpserver 2.0.0 the two libraries no longer depend on each other.
