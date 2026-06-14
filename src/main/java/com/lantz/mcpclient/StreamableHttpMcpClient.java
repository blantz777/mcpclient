package com.lantz.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Implements the MCP Streamable HTTP transport (2024-11-05).
 *
 * <p>All JSON-RPC 2.0 messages are sent as {@code POST /mcp} with {@code Content-Type:
 * application/json} and {@code Accept: application/json, text/event-stream}. The server may reply
 * with either a plain JSON object ({@code application/json}) or a single-response SSE stream
 * ({@code text/event-stream}); both are handled — SSE bodies are unwrapped via {@link
 * #extractSseJson(String)} to recover the embedded JSON-RPC message. The {@code Mcp-Session-Id}
 * header received in the {@code initialize} response is attached to every subsequent request.
 *
 * <p>Only the request/response pattern is supported; the optional GET SSE stream for
 * server-initiated notifications is not used.
 *
 * <p>Created by {@link McpClientSupport#forHttp(String, String, Duration, List)}; not used directly
 * by consumers.
 */
final class StreamableHttpMcpClient implements McpClient {

  private static final Logger log = LoggerFactory.getLogger(StreamableHttpMcpClient.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String TEXT_CONTENT_TYPE = "text";

  private final String mcpUrl;
  private final Duration timeout;
  private final Map<String, String> extraHeaders;
  private final java.net.http.HttpClient http;
  private final AtomicLong idGen = new AtomicLong(1);
  private volatile String sessionId;

  StreamableHttpMcpClient(final String baseUrl, final Duration timeout, final List<String> headers)
      throws Exception {
    this.mcpUrl = baseUrl.endsWith("/mcp") ? baseUrl : baseUrl + "/mcp";
    this.timeout = timeout;
    this.extraHeaders = parseHeaders(headers);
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
    checkError(jsonBody(resp), "initialize");
  }

  @Override
  public List<ToolSpecification> listTools() {
    try {
      final String body =
          jsonBody(post(buildRequest("tools/list", MAPPER.createObjectNode()), sessionId));
      checkError(body, "tools/list");
      final List<ToolSpecification> specs = new ArrayList<>();
      for (final JsonNode tool : MAPPER.readTree(body).path("result").path("tools")) {
        specs.add(McpJsonSchemaParser.toToolSpec(tool));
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
      final String body = jsonBody(post(buildRequest("tools/call", params), sessionId));
      checkError(body, "tools/call");
      final StringBuilder contentBuilder = new StringBuilder();
      for (final JsonNode item : MAPPER.readTree(body).path("result").path("content")) {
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

  // ── Request/response helpers ──────────────────────────────────────────────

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
            .header("Accept", "application/json, text/event-stream")
            .timeout(timeout)
            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
    extraHeaders.forEach(requestBuilder::header);
    if (sid != null) requestBuilder.header("Mcp-Session-Id", sid);
    return http.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** Returns the JSON-RPC body, unwrapping an SSE ({@code text/event-stream}) frame if present. */
  private static String jsonBody(final HttpResponse<String> resp) {
    final String contentType = resp.headers().firstValue("Content-Type").orElse("");
    return contentType.toLowerCase(Locale.ROOT).contains("text/event-stream")
        ? SseSupport.extractSseJson(resp.body())
        : resp.body();
  }

  private static void checkError(final String responseBody, final String method) throws Exception {
    final JsonNode node = MAPPER.readTree(responseBody);
    if (node.has("error")) {
      throw new RuntimeException(
          method + " error: " + node.path("error").path("message").asText(responseBody));
    }
  }

  // ── Header parsing ────────────────────────────────────────────────────────

  /**
   * Parses a list of {@code "Name: Value"} header strings into an ordered name→value map.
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
        log.warn("StreamableHttpMcpClient: ignoring malformed header (no ':'): {}", raw);
        continue;
      }
      final String key = raw.substring(0, colon).trim();
      final String value = raw.substring(colon + 1).trim();
      if (key.isEmpty()) {
        log.warn("StreamableHttpMcpClient: ignoring header with blank name: {}", raw);
        continue;
      }
      result.put(key, value);
    }
    return result;
  }
}
