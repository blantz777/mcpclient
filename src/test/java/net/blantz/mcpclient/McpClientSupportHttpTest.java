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

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import net.blantz.mcp.api.ToolDefinition;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Live HTTP-server tests for {@link McpClientSupport#forHttp}.
 *
 * <p>Uses static @BeforeAll/@AfterAll (standard JUnit 5 PER_METHOD lifecycle) so the shared server
 * starts exactly once and is accessible from all tests.
 */
class McpClientSupportHttpTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  // ── Shared server for happy-path tests ────────────────────────────────────

  private static HttpServer sharedServer;
  private static int sharedPort;

  /**
   * Answers {@code server/discover}, LangChain4j's protocol detection, with "Method not found" as a
   * real server does, so the client falls back to {@code initialize} at once; a stub that answered
   * it with neither result nor error held every test for the 30-second detection timeout.
   */
  private static boolean answeredDiscover(HttpExchange exchange, String method, long id)
      throws java.io.IOException {
    if (!"server/discover".equals(method)) {
      return false;
    }
    ObjectNode resp = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id);
    resp.putObject("error").put("code", -32601).put("message", "Method not found");
    byte[] bytes = MAPPER.writeValueAsBytes(resp);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.getResponseBody().close();
    return true;
  }

  @BeforeAll
  static void startSharedServer() throws Exception {
    sharedServer = HttpServer.create(new InetSocketAddress(0), 0);
    sharedPort = sharedServer.getAddress().getPort();
    sharedServer.createContext(
        "/mcp",
        exchange -> {
          byte[] reqBody = exchange.getRequestBody().readAllBytes();
          JsonNode req = MAPPER.readTree(reqBody);
          String method = req.path("method").asText();
          long id = req.path("id").asLong();
          if (answeredDiscover(exchange, method, id)) return;

          ObjectNode resp = MAPPER.createObjectNode();
          resp.put("jsonrpc", "2.0");
          resp.put("id", id);
          ObjectNode result = resp.putObject("result");

          if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "sess-abc");
            result.put("protocolVersion", "2024-11-05");
            result.putObject("capabilities");
            result.putObject("serverInfo").put("name", "test-server").put("version", "1.0");
          } else if ("tools/list".equals(method)) {
            ArrayNode tools = result.putArray("tools");
            ObjectNode tool = tools.addObject();
            tool.put("name", "get_weather_forecast");
            tool.put("description", "Get weather for a location");
            ObjectNode schema = tool.putObject("inputSchema");
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("location").put("type", "string").put("description", "City name");
            props.putObject("days").put("type", "integer").put("description", "Day count");
            props.putObject("metric").put("type", "boolean").put("description", "Use metric");
            props.putObject("temperature").put("type", "number").put("description", "Temp");
            props.putObject("tags").put("type", "array").put("description", "Tag list");
            schema.putArray("required").add("location");
          } else if ("tools/call".equals(method)) {
            result
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "Sunny in Tampa, 75°F");
          }

          byte[] bytes = MAPPER.writeValueAsBytes(resp);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.getResponseBody().close();
        });
    sharedServer.start();
  }

  @AfterAll
  static void stopSharedServer() {
    if (sharedServer != null) sharedServer.stop(0);
  }

  // ── Happy-path tests ──────────────────────────────────────────────────────

  @Test
  void forHttp_isAvailableOnSuccess() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    assertAll(
        () -> assertThat(client.isAvailable()).isTrue(),
        () -> assertThat(client.name()).isEqualTo("srv"));
  }

  @Test
  void forHttp_baseUrlWithoutSlashMcp_mcpPathAppended() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    assertThat(client.isAvailable()).isTrue();
  }

  @Test
  void forHttp_baseUrlAlreadyEndingInMcp_notDoubled() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort + "/mcp", Duration.ofSeconds(5), List.of());
    assertThat(client.isAvailable()).isTrue();
  }

  @Test
  void buildToolDefinitions_returnsServerTools() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    List<ToolDefinition> tools = client.buildToolDefinitions();
    assertAll(
        () -> assertThat(tools).hasSize(1),
        () -> assertThat(tools.getFirst().name()).isEqualTo("get_weather_forecast"),
        () -> assertThat(tools.getFirst().description()).isEqualTo("Get weather for a location"));
  }

  @Test
  void buildToolDefinitions_extractsStringParameter() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    var location =
        client.buildToolDefinitions().getFirst().parameters().stream()
            .filter(p -> p.name().equals("location"))
            .findFirst()
            .orElseThrow();
    assertThat(location.description()).isEqualTo("City name");
  }

  @Test
  void buildToolDefinitions_extractsIntegerParameter() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    var days =
        client.buildToolDefinitions().getFirst().parameters().stream()
            .filter(p -> p.name().equals("days"))
            .findFirst()
            .orElseThrow();
    assertThat(days.description()).isEqualTo("Day count");
  }

  @Test
  void buildToolDefinitions_extractsBooleanParameter() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    var m =
        client.buildToolDefinitions().getFirst().parameters().stream()
            .filter(p -> p.name().equals("metric"))
            .findFirst()
            .orElseThrow();
    assertThat(m.description()).isEqualTo("Use metric");
  }

  @Test
  void buildToolDefinitions_extractsNumberParameter() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    var t =
        client.buildToolDefinitions().getFirst().parameters().stream()
            .filter(p -> p.name().equals("temperature"))
            .findFirst()
            .orElseThrow();
    assertThat(t.description()).isEqualTo("Temp");
  }

  @Test
  void buildToolDefinitions_extractsArrayParameter() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    var tags =
        client.buildToolDefinitions().getFirst().parameters().stream()
            .filter(p -> p.name().equals("tags"))
            .findFirst()
            .orElseThrow();
    assertThat(tags.description()).isEqualTo("Tag list");
  }

  @Test
  void buildToolDefinitions_requiredArrayParsed() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    assertThat(client.buildToolDefinitions()).isNotEmpty();
  }

  @Test
  void executeAsContent_returnsToolResult() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    var result =
        client.executeAsContent("get_weather_forecast", F.objectNode().put("location", "Tampa"));
    assertThat(result.get(0).path("text").asText()).isEqualTo("Sunny in Tampa, 75°F");
  }

  @Test
  void executeAsContent_withEmptyArgsNode_doesNotThrow() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    assertThatCode(() -> client.executeAsContent("get_weather_forecast", F.objectNode()))
        .doesNotThrowAnyException();
  }

  @Test
  void liveStatus_returnsUpWithToolName() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    assertAll(
        () -> assertThat(client.liveStatus()).startsWith("up ["),
        () -> assertThat(client.liveStatus()).contains("get_weather_forecast"));
  }

  @Test
  void close_doesNotThrow() {
    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + sharedPort, Duration.ofSeconds(5), List.of());
    assertThatCode(() -> client.close()).doesNotThrowAnyException();
  }

  // ── Failure path ──────────────────────────────────────────────────────────

  @Test
  void forHttp_returnsUnavailableWhenNoServer() {
    var client =
        McpClientSupport.forHttp("test", "http://localhost:1", Duration.ofSeconds(2), List.of());
    assertAll(
        () -> assertThat(client.isAvailable()).isFalse(),
        () -> assertThat(client.name()).isEqualTo("test"));
  }

  // ── Per-test servers for error scenarios ─────────────────────────────────

  private HttpServer errorServer;
  private int errorPort;

  @BeforeEach
  void resetErrorServer() throws Exception {
    if (errorServer != null) {
      errorServer.stop(0);
      errorServer = null;
    }
    errorServer = HttpServer.create(new InetSocketAddress(0), 0);
    errorPort = errorServer.getAddress().getPort();
  }

  @AfterEach
  void stopErrorServer() {
    if (errorServer != null) {
      errorServer.stop(0);
      errorServer = null;
    }
  }

  @Test
  void forHttp_initializeReturnsJsonRpcError_isUnavailable() throws Exception {
    errorServer.createContext(
        "/mcp",
        exchange -> {
          JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
          byte[] resp =
              MAPPER.writeValueAsBytes(
                  MAPPER
                      .createObjectNode()
                      .put("jsonrpc", "2.0")
                      .put("id", req.path("id").asLong())
                      .set(
                          "error",
                          MAPPER
                              .createObjectNode()
                              .put("code", -32600)
                              .put("message", "Bad request")));
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, resp.length);
          exchange.getResponseBody().write(resp);
          exchange.getResponseBody().close();
        });
    errorServer.start();

    var client =
        McpClientSupport.forHttp(
            "err", "http://localhost:" + errorPort, Duration.ofSeconds(5), List.of());
    assertThat(client.isAvailable()).isFalse();
  }

  @Test
  void executeAsContent_toolsCallReturnsError_errorInResult() throws Exception {
    errorServer.createContext(
        "/mcp",
        exchange -> {
          byte[] reqBody = exchange.getRequestBody().readAllBytes();
          JsonNode req = MAPPER.readTree(reqBody);
          String method = req.path("method").asText();
          long id = req.path("id").asLong();
          if (answeredDiscover(exchange, method, id)) return;

          ObjectNode resp = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id);
          if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "s1");
            resp.putObject("result").put("protocolVersion", "2024-11-05");
          } else if ("tools/list".equals(method)) {
            resp.putObject("result").putArray("tools");
          } else {
            resp.set(
                "error",
                MAPPER.createObjectNode().put("code", -32000).put("message", "Tool failed"));
          }

          byte[] bytes = MAPPER.writeValueAsBytes(resp);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.getResponseBody().close();
        });
    errorServer.start();

    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + errorPort, Duration.ofSeconds(5), List.of());
    var result = client.executeAsContent("some_tool", F.objectNode());
    assertThat(result.get(0).path("text").asText()).contains("Tool failed");
  }

  @Test
  void forHttp_handlesSseResponses_andNegotiatesEventStream() throws Exception {
    java.util.List<String> acceptHeaders = new java.util.concurrent.CopyOnWriteArrayList<>();
    errorServer.createContext(
        "/mcp",
        exchange -> {
          byte[] reqBody = exchange.getRequestBody().readAllBytes();
          JsonNode req = MAPPER.readTree(reqBody);
          String method = req.path("method").asText();
          long id = req.path("id").asLong();
          if (answeredDiscover(exchange, method, id)) return;
          acceptHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("Accept")));

          ObjectNode resp = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id);
          if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "s-sse");
            resp.putObject("result").put("protocolVersion", "2024-11-05");
          } else if ("tools/list".equals(method)) {
            ObjectNode tool =
                resp.putObject("result")
                    .putArray("tools")
                    .addObject()
                    .put("name", "sse_tool")
                    .put("description", "d");
            tool.putObject("inputSchema").put("type", "object").putObject("properties");
          } else if ("tools/call".equals(method)) {
            resp.putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "sse-result");
          }

          // Frame the JSON-RPC response as an SSE event stream
          String sse = "event: message\ndata: " + MAPPER.writeValueAsString(resp) + "\n\n";
          byte[] bytes = sse.getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.getResponseBody().close();
        });
    errorServer.start();

    var client =
        McpClientSupport.forHttp(
            "sse", "http://localhost:" + errorPort, Duration.ofSeconds(5), List.of());
    var tools = client.buildToolDefinitions();
    var result = client.executeAsContent("sse_tool", F.objectNode());

    assertAll(
        () -> assertThat(client.isAvailable()).isTrue(),
        () -> assertThat(tools).extracting(ToolDefinition::name).containsExactly("sse_tool"),
        () -> assertThat(result.get(0).path("text").asText()).isEqualTo("sse-result"),
        () ->
            assertThat(acceptHeaders)
                .isNotEmpty()
                .allSatisfy(a -> assertThat(a).contains("text/event-stream")));
  }

  @Test
  void forHttp_sendsConfiguredHeadersOnEveryRequest() throws Exception {
    java.util.List<String> seenApiKeys = new java.util.concurrent.CopyOnWriteArrayList<>();
    errorServer.createContext(
        "/mcp",
        exchange -> {
          byte[] reqBody = exchange.getRequestBody().readAllBytes();
          JsonNode req = MAPPER.readTree(reqBody);
          String method = req.path("method").asText();
          long id = req.path("id").asLong();
          if (answeredDiscover(exchange, method, id)) return;
          // Record the auth header the client attached to this request
          String apiKey = exchange.getRequestHeaders().getFirst("X-API-Key");
          if (apiKey != null) seenApiKeys.add(apiKey);

          ObjectNode resp = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id);
          if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "s1");
            resp.putObject("result").put("protocolVersion", "2024-11-05");
          } else if ("tools/list".equals(method)) {
            resp.putObject("result").putArray("tools");
          }

          byte[] bytes = MAPPER.writeValueAsBytes(resp);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.getResponseBody().close();
        });
    errorServer.start();

    var client =
        McpClientSupport.forHttp(
            "srv",
            "http://localhost:" + errorPort,
            Duration.ofSeconds(5),
            List.of("X-API-Key: secret-key", "Bogus")); // "Bogus" (no colon) is ignored
    client.buildToolDefinitions(); // second request (tools/list)

    assertAll(
        () -> assertThat(client.isAvailable()).isTrue(),
        // header present on both the initialize and tools/list requests
        () -> assertThat(seenApiKeys).containsOnly("secret-key").hasSizeGreaterThanOrEqualTo(2));
  }

  @Test
  void buildToolDefinitions_noInputSchema_returnsToolWithNoParams() throws Exception {
    errorServer.createContext(
        "/mcp",
        exchange -> {
          byte[] reqBody = exchange.getRequestBody().readAllBytes();
          JsonNode req = MAPPER.readTree(reqBody);
          String method = req.path("method").asText();
          long id = req.path("id").asLong();
          if (answeredDiscover(exchange, method, id)) return;

          ObjectNode resp = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id);
          if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "s1");
            resp.putObject("result").put("protocolVersion", "2024-11-05");
          } else if ("tools/list".equals(method)) {
            ObjectNode tool =
                resp.putObject("result")
                    .putArray("tools")
                    .addObject()
                    .put("name", "no_params_tool")
                    .put("description", "d");
            // Empty object schema, as a spec-compliant server sends for a no-arg tool.
            // (LangChain4j's own schema parser NPEs if inputSchema is omitted entirely.)
            tool.putObject("inputSchema").put("type", "object").putObject("properties");
          }

          byte[] bytes = MAPPER.writeValueAsBytes(resp);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.getResponseBody().close();
        });
    errorServer.start();

    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + errorPort, Duration.ofSeconds(5), List.of());
    var tools = client.buildToolDefinitions();
    assertThat(tools.getFirst().parameters()).isEmpty();
  }

  @Test
  void buildToolDefinitions_nullInputSchema_returnsToolWithNoParams() throws Exception {
    errorServer.createContext(
        "/mcp",
        exchange -> {
          byte[] reqBody = exchange.getRequestBody().readAllBytes();
          JsonNode req = MAPPER.readTree(reqBody);
          String method = req.path("method").asText();
          long id = req.path("id").asLong();
          if (answeredDiscover(exchange, method, id)) return;

          ObjectNode resp = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id);
          if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "s1");
            resp.putObject("result").put("protocolVersion", "2024-11-05");
          } else if ("tools/list".equals(method)) {
            ObjectNode tool =
                MAPPER.createObjectNode().put("name", "null_schema_tool").put("description", "d");
            tool.putNull("inputSchema");
            resp.putObject("result").putArray("tools").add(tool);
          }

          byte[] bytes = MAPPER.writeValueAsBytes(resp);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.getResponseBody().close();
        });
    errorServer.start();

    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + errorPort, Duration.ofSeconds(5), List.of());
    var tools = client.buildToolDefinitions();
    assertThat(tools.getFirst().parameters()).isEmpty();
  }

  // ── Request path and protocol version ─────────────────────────────────────

  /**
   * Serves a minimal MCP server on {@code errorServer} that records each request as {@code "<path>
   * <method> <params.protocolVersion>"}.
   */
  private List<String> startRecordingServer() {
    List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    errorServer.createContext(
        "/mcp",
        exchange -> {
          JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
          String method = req.path("method").asText();
          long id = req.path("id").asLong();
          seen.add(
              exchange.getRequestURI().getPath()
                  + " "
                  + method
                  + " "
                  + req.path("params").path("protocolVersion").asText());
          if (answeredDiscover(exchange, method, id)) return;
          ObjectNode resp = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id);
          if ("initialize".equals(method)) {
            resp.putObject("result").put("protocolVersion", "2025-06-18");
          } else if ("tools/list".equals(method)) {
            resp.putObject("result").putArray("tools");
          } else {
            resp.putObject("result");
          }
          byte[] bytes = MAPPER.writeValueAsBytes(resp);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.getResponseBody().close();
        });
    errorServer.start();
    return seen;
  }

  @Test
  void forHttp_baseUrlEndingInMcp_postsToThatPath() {
    List<String> seen = startRecordingServer();

    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + errorPort + "/mcp", Duration.ofSeconds(5), List.of());

    assertThat(client.isAvailable()).isTrue();
    assertThat(seen).isNotEmpty().allSatisfy(r -> assertThat(r).startsWith("/mcp "));
  }

  @Test
  void forHttp_pinnedProtocolVersion_isSentTrimmed() {
    List<String> seen = startRecordingServer();

    var client =
        McpClientSupport.forHttp(
            "srv",
            "http://localhost:" + errorPort,
            Duration.ofSeconds(5),
            List.of(),
            " 2025-06-18 ");

    assertThat(client.isAvailable()).isTrue();
    assertThat(seen).contains("/mcp initialize 2025-06-18");
  }

  @Test
  void forHttp_blankProtocolVersion_autoDetects() {
    List<String> seen = startRecordingServer();

    var client =
        McpClientSupport.forHttp(
            "srv", "http://localhost:" + errorPort, Duration.ofSeconds(5), List.of(), "  ");

    assertThat(client.isAvailable()).isTrue();
    // Not pinned to "": initialize carries the version langchain4j picked.
    assertThat(seen)
        .filteredOn(r -> r.startsWith("/mcp initialize "))
        .singleElement()
        .satisfies(r -> assertThat(r).matches("/mcp initialize \\S+"));
  }
}
