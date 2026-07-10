package com.lantz.mcpclient;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.mcpserver.pojo.ToolDefinition;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class McpClientSupportTest {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  @Mock McpClient mockClient;

  /** Build an instance bypassing the static factories via reflection. */
  private McpClientSupport available(String name) throws Exception {
    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class, boolean.class);
    c.setAccessible(true);
    return c.newInstance(name, mockClient, true);
  }

  private McpClientSupport unavailable(String name) throws Exception {
    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class, boolean.class);
    c.setAccessible(true);
    return c.newInstance(name, null, false);
  }

  // ── name() / isAvailable() ────────────────────────────────────────────────

  @Test
  void name_returnsConstructorValue() throws Exception {
    assertThat(available("my-server").name()).isEqualTo("my-server");
  }

  @Test
  void isAvailable_trueWhenConnected() throws Exception {
    assertThat(available("s").isAvailable()).isTrue();
  }

  @Test
  void isAvailable_falseWhenUnavailable() throws Exception {
    assertThat(unavailable("s").isAvailable()).isFalse();
  }

  // ── buildToolDefinitions() ────────────────────────────────────────────────

  @Test
  void buildToolDefinitions_emptyWhenUnavailable() throws Exception {
    assertThat(unavailable("s").buildToolDefinitions()).isEmpty();
  }

  @Test
  void buildToolDefinitions_returnsOneToolPerSpec() throws Exception {
    ToolSpecification spec =
        ToolSpecification.builder().name("do_something").description("does something").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    List<ToolDefinition> tools = available("s").buildToolDefinitions();
    assertAll(
        () -> assertThat(tools).hasSize(1),
        () -> assertThat(tools.getFirst().name()).isEqualTo("do_something"),
        () -> assertThat(tools.getFirst().description()).isEqualTo("does something"));
  }

  @Test
  void buildToolDefinitions_usesNameWhenDescriptionNull() throws Exception {
    ToolSpecification spec = ToolSpecification.builder().name("my_tool").description(null).build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().description()).isEqualTo("my_tool");
  }

  @Test
  void buildToolDefinitions_returnsEmptyOnListToolsException() throws Exception {
    when(mockClient.listTools()).thenThrow(new RuntimeException("connection refused"));
    assertThat(available("s").buildToolDefinitions()).isEmpty();
  }

  @Test
  void buildToolDefinitions_extractsStringParameter() throws Exception {
    var schema = JsonObjectSchema.builder().addStringProperty("city", "The city name").build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("get_weather")
            .description("Get weather")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertAll(
        () -> assertThat(tools.getFirst().parameters()).hasSize(1),
        () -> assertThat(tools.getFirst().parameters().getFirst().name()).isEqualTo("city"),
        () ->
            assertThat(tools.getFirst().parameters().getFirst().description())
                .isEqualTo("The city name"));
  }

  @Test
  void buildToolDefinitions_paramInRequiredListIsNotOptional() throws Exception {
    var schema =
        JsonObjectSchema.builder()
            .addStringProperty("city", "The city name")
            .required("city")
            .build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("get_weather")
            .description("Get weather")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().optional()).isFalse();
  }

  @Test
  void buildToolDefinitions_paramNotInRequiredListIsOptional() throws Exception {
    var schema =
        JsonObjectSchema.builder()
            .addStringProperty("city", "The city name")
            .addStringProperty("units", "Units system")
            .required("city")
            .build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("get_weather")
            .description("Get weather")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var params = available("s").buildToolDefinitions().getFirst().parameters();
    var city = params.stream().filter(p -> p.name().equals("city")).findFirst().orElseThrow();
    var units = params.stream().filter(p -> p.name().equals("units")).findFirst().orElseThrow();
    assertAll(
        () -> assertThat(city.optional()).isFalse(), () -> assertThat(units.optional()).isTrue());
  }

  @Test
  void buildToolDefinitions_noRequiredListMeansEveryParamIsOptional() throws Exception {
    // JSON Schema semantics: an absent `required` array means nothing is mandated.
    var schema = JsonObjectSchema.builder().addStringProperty("city", "The city name").build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("get_weather")
            .description("Get weather")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().optional()).isTrue();
  }

  // ── executeAsContent() ────────────────────────────────────────────────────

  @Test
  void executeAsContent_unavailableReturnsErrorMessage() throws Exception {
    var result = unavailable("gone").executeAsContent("tool", F.objectNode());
    assertThat(result.get(0).path("text").asText()).contains("gone", "unavailable");
  }

  @Test
  void executeAsContent_returnsTextContentOnSuccess() throws Exception {
    when(mockClient.executeTool(any())).thenReturn("the result");
    var result = available("s").executeAsContent("my_tool", F.objectNode());
    assertAll(
        () -> assertThat(result.get(0).path("type").asText()).isEqualTo("text"),
        () -> assertThat(result.get(0).path("text").asText()).isEqualTo("the result"));
  }

  @Test
  void executeAsContent_returnsEmptyTextWhenResultNull() throws Exception {
    when(mockClient.executeTool(any())).thenReturn(null);
    var result = available("s").executeAsContent("tool", F.objectNode());
    assertThat(result.get(0).path("text").asText()).isEmpty();
  }

  @Test
  void executeAsContent_returnsErrorTextOnException() throws Exception {
    when(mockClient.executeTool(any())).thenThrow(new RuntimeException("boom"));
    var result = available("s").executeAsContent("tool", F.objectNode());
    assertThat(result.get(0).path("text").asText()).contains("boom");
  }

  // ── liveStatus() ──────────────────────────────────────────────────────────

  @Test
  void liveStatus_downWhenClientNull() throws Exception {
    assertThat(unavailable("s").liveStatus()).isEqualTo("down");
  }

  @Test
  void liveStatus_upWithToolNames() throws Exception {
    ToolSpecification spec = ToolSpecification.builder().name("echo").description("d").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));
    assertThat(available("s").liveStatus()).isEqualTo("up [echo]");
  }

  @Test
  void liveStatus_downOnException() throws Exception {
    when(mockClient.listTools()).thenThrow(new RuntimeException("dead"));
    assertThat(available("s").liveStatus()).isEqualTo("down");
  }

  // ── close() ───────────────────────────────────────────────────────────────

  @Test
  void close_callsClientClose() throws Exception {
    available("s").close();
    verify(mockClient).close();
  }

  @Test
  void close_noopWhenClientNull() throws Exception {
    assertThatCode(() -> unavailable("s").close()).doesNotThrowAnyException();
  }

  @Test
  void close_swallowsCloseException() throws Exception {
    doThrow(new Exception("close failed")).when(mockClient).close();
    assertThatCode(() -> available("s").close()).doesNotThrowAnyException();
  }

  // ── forStdio() — failure path ─────────────────────────────────────────────

  @Test
  void forStdio_returnsUnavailableOnConnectionFailure() {
    // A nonexistent command causes StdioMcpTransport to throw during client init
    var client =
        McpClientSupport.forStdio(
            "bad", List.of("nonexistent-command-xyz"), Duration.ofMillis(500), "1.0.0");
    assertAll(
        () -> assertThat(client.isAvailable()).isFalse(),
        () -> assertThat(client.name()).isEqualTo("bad"));
  }

  // Live HTTP server tests are in McpClientSupportHttpTest (standalone class,
  // no @ExtendWith(MockitoExtension) to avoid @BeforeAll lifecycle conflict).

  // ── extractJar() ─────────────────────────────────────────────────────────

  @Test
  void extractJar_throwsWhenResourceMissing() {
    assertThatThrownBy(() -> McpClientSupport.extractJar("/mcp/does-not-exist.jar"))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("not found");
  }

  @Test
  void extractJar_copiesResourceToTempFile() throws Exception {
    Path dest = McpClientSupport.extractJar("/mcp/dummy.jar");
    assertAll(() -> assertThat(dest).exists(), () -> assertThat(dest.toString()).endsWith(".jar"));
  }

  // ── descriptionOf() via buildToolDefinitions — all schema types ───────────

  @Test
  void buildToolDefinitions_extractsNumberParameter() throws Exception {
    var schema =
        JsonObjectSchema.builder()
            .addProperty("amount", JsonNumberSchema.builder().description("Amount").build())
            .build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("charge_amount")
            .description("d")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().description()).isEqualTo("Amount");
  }

  @Test
  void buildToolDefinitions_extractsIntegerParameter() throws Exception {
    var schema =
        JsonObjectSchema.builder()
            .addProperty("count", JsonIntegerSchema.builder().description("Count").build())
            .build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("repeat_count")
            .description("d")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().description()).isEqualTo("Count");
  }

  @Test
  void buildToolDefinitions_extractsBooleanParameter() throws Exception {
    var schema =
        JsonObjectSchema.builder()
            .addProperty("flag", JsonBooleanSchema.builder().description("Flag").build())
            .build();
    ToolSpecification spec =
        ToolSpecification.builder().name("toggle_flag").description("d").parameters(schema).build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().description()).isEqualTo("Flag");
  }

  @Test
  void buildToolDefinitions_extractsArrayParameter() throws Exception {
    var schema =
        JsonObjectSchema.builder()
            .addProperty(
                "items",
                JsonArraySchema.builder()
                    .description("Items list")
                    .items(JsonStringSchema.builder().build())
                    .build())
            .build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("process_items")
            .description("d")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().description()).isEqualTo("Items list");
  }

  @Test
  void buildToolDefinitions_extractsEnumParameter() throws Exception {
    var schema =
        JsonObjectSchema.builder()
            .addProperty(
                "mode", JsonEnumSchema.builder().description("Mode").enumValues("a", "b").build())
            .build();
    ToolSpecification spec =
        ToolSpecification.builder().name("set_mode").description("d").parameters(schema).build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().description()).isEqualTo("Mode");
  }

  @Test
  void buildToolDefinitions_extractsObjectParameter() throws Exception {
    var nested = JsonObjectSchema.builder().description("Nested object").build();
    var schema = JsonObjectSchema.builder().addProperty("config", nested).build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("configure_object")
            .description("d")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters().getFirst().description()).isEqualTo("Nested object");
  }

  @Test
  void buildToolDefinitions_unknownSchemaTypeReturnsEmptyDescription() throws Exception {
    // Custom JsonSchemaElement subtype hits the default branch in descriptionOf()
    JsonSchemaElement unknown = new JsonSchemaElement() {};
    var schema = JsonObjectSchema.builder().addProperty("x", unknown).build();
    ToolSpecification spec =
        ToolSpecification.builder()
            .name("unknown_type_tool")
            .description("d")
            .parameters(schema)
            .build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    // Unknown type → desc is null → falls back to empty string
    assertThat(tools.getFirst().parameters().getFirst().description()).isEmpty();
  }

  @Test
  void buildToolDefinitions_nullSchemaYieldsNoParameters() throws Exception {
    ToolSpecification spec = ToolSpecification.builder().name("no_params").description("d").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters()).isEmpty();
  }

  @Test
  void toolDefinition_executorDelegatesBackToExecuteAsContent() throws Exception {
    when(mockClient.executeTool(any())).thenReturn("content from server");
    ToolSpecification spec = ToolSpecification.builder().name("my_tool").description("d").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    McpClientSupport support = available("s");
    var tools = support.buildToolDefinitions();
    // Call the executor on the built ToolDefinition — exercises line 316 lambda
    var result = tools.getFirst().executeTool(F.objectNode(), "key");
    assertThat(result.get(0).path("text").asText()).isEqualTo("content from server");
  }

  // ── available=true but client=null edge cases ─────────────────────────────

  /** Covers the client==null branch of buildToolDefinitions' || condition (L190). */
  @Test
  void buildToolDefinitions_emptyWhenAvailableTrueButClientNull() throws Exception {
    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class, boolean.class);
    c.setAccessible(true);
    McpClientSupport support = c.newInstance("s", null, true);
    assertThat(support.buildToolDefinitions()).isEmpty();
  }

  /** Covers the client==null branch of executeAsContent's || condition (L217). */
  @Test
  void executeAsContent_unavailableWhenAvailableTrueButClientNull() throws Exception {
    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class, boolean.class);
    c.setAccessible(true);
    McpClientSupport support = c.newInstance("ghost", null, true);
    var result = support.executeAsContent("tool", F.objectNode());
    assertThat(result.get(0).path("text").asText()).contains("ghost", "unavailable");
  }

  /** Covers schema.properties()==null branch in extractParameters (L334). */
  @Test
  void buildToolDefinitions_nullPropertiesYieldsNoParameters() throws Exception {
    // builder() always initializes properties to a LinkedHashMap, so use reflection
    // to force it to null — the only way to hit the schema.properties()==null branch
    JsonObjectSchema schema = JsonObjectSchema.builder().build();
    java.lang.reflect.Field f = schema.getClass().getDeclaredField("properties");
    f.setAccessible(true);
    f.set(schema, null);

    ToolSpecification spec =
        ToolSpecification.builder().name("no_props").description("d").parameters(schema).build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    var tools = available("s").buildToolDefinitions();
    assertThat(tools.getFirst().parameters()).isEmpty();
  }

  // ── predicateFromName() ───────────────────────────────────────────────────

  @Test
  void predicate_matchesKeywordInPrompt() {
    Predicate<String> p = McpClientSupport.predicateFromName("get_weather_forecast");
    assertAll(
        () -> assertThat(p.test("what is the weather today")).isTrue(),
        () -> assertThat(p.test("give me a forecast")).isTrue());
  }

  @Test
  void predicate_noMatchOnUnrelatedPrompt() {
    Predicate<String> p = McpClientSupport.predicateFromName("get_weather_forecast");
    assertThat(p.test("tell me a joke")).isFalse();
  }

  @Test
  void predicate_alwaysFalseWhenAllWordsAreSkipWords() {
    Predicate<String> p = McpClientSupport.predicateFromName("get_to");
    assertThat(p.test("anything")).isFalse();
  }

  @Test
  void predicate_falseForNullPrompt() {
    Predicate<String> p = McpClientSupport.predicateFromName("run_analysis");
    assertThat(p.test(null)).isFalse();
  }

  @Test
  void predicate_falseForBlankPrompt() {
    Predicate<String> p = McpClientSupport.predicateFromName("run_analysis");
    assertThat(p.test("   ")).isFalse();
  }

  @Test
  void predicate_caseInsensitiveMatch() {
    Predicate<String> p = McpClientSupport.predicateFromName("run_analysis");
    assertThat(p.test("Run an ANALYSIS now")).isTrue();
  }

  @Test
  void predicate_deduplicatesKeywords() {
    // "echo_echo" → one keyword "echo", not two
    Predicate<String> p = McpClientSupport.predicateFromName("echo_echo");
    assertThat(p.test("echo something")).isTrue();
  }

  @Test
  void predicate_filtersShortWords() {
    // "do_it" → "do" length 2 filtered, "it" length 2 filtered → empty → always false
    Predicate<String> p = McpClientSupport.predicateFromName("do_it");
    assertThat(p.test("just do it")).isFalse();
  }

  // ── parseHeaders() ────────────────────────────────────────────────────────

  @Test
  void parseHeaders_nullYieldsEmptyMap() {
    assertThat(StreamableHttpMcpClient.parseHeaders(null)).isEmpty();
  }

  @Test
  void parseHeaders_parsesNameAndValueTrimmingWhitespace() {
    var headers =
        StreamableHttpMcpClient.parseHeaders(
            List.of("X-API-Key:  secret ", "Authorization:Bearer t"));
    assertAll(
        () -> assertThat(headers).hasSize(2),
        () -> assertThat(headers.get("X-API-Key")).isEqualTo("secret"),
        () -> assertThat(headers.get("Authorization")).isEqualTo("Bearer t"));
  }

  @Test
  void parseHeaders_valueMayContainColons() {
    var headers = StreamableHttpMcpClient.parseHeaders(List.of("X-Url: http://host:8080/path"));
    assertThat(headers.get("X-Url")).isEqualTo("http://host:8080/path");
  }

  @Test
  void parseHeaders_skipsBlankNullAndMalformedEntries() {
    var headers =
        StreamableHttpMcpClient.parseHeaders(
            java.util.Arrays.asList("", "   ", null, "no-colon-here", ": blank-name", "Good: v"));
    assertAll(
        () -> assertThat(headers).hasSize(1), () -> assertThat(headers.get("Good")).isEqualTo("v"));
  }

  @Test
  void parseHeaders_laterEntryOverridesEarlierSameName() {
    var headers = StreamableHttpMcpClient.parseHeaders(List.of("X-Key: first", "X-Key: second"));
    assertAll(
        () -> assertThat(headers).hasSize(1),
        () -> assertThat(headers.get("X-Key")).isEqualTo("second"));
  }

  // ── extractSseJson() ──────────────────────────────────────────────────────

  private static final ObjectMapper M = new ObjectMapper();

  @Test
  void extractSseJson_singleEvent_returnsEmbeddedJson() throws Exception {
    String sse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n\n";
    assertThat(M.readTree(SseSupport.extractSseJson(sse)).path("id").asInt()).isEqualTo(1);
  }

  @Test
  void extractSseJson_multiLineDataConcatenatedWithNewline() throws Exception {
    String sse = "data: {\"jsonrpc\":\"2.0\",\ndata: \"id\":7}\n\n";
    assertThat(M.readTree(SseSupport.extractSseJson(sse)).path("id").asInt()).isEqualTo(7);
  }

  @Test
  void extractSseJson_crlfLineEndingsStripped() throws Exception {
    String sse = "event: message\r\ndata: {\"id\":3}\r\n\r\n";
    assertThat(M.readTree(SseSupport.extractSseJson(sse)).path("id").asInt()).isEqualTo(3);
  }

  @Test
  void extractSseJson_skipsNonJsonEvent_returnsFirstValid() throws Exception {
    String sse = "data: not json at all\n\ndata: {\"result\":{}}\n\n";
    assertThat(M.readTree(SseSupport.extractSseJson(sse)).has("result")).isTrue();
  }

  @Test
  void extractSseJson_validJsonButNotJsonRpc_returnsBodyUnchanged() {
    String sse = "data: {\"foo\":1}\n\n"; // no jsonrpc/result/error/id keys
    assertThat(SseSupport.extractSseJson(sse)).isEqualTo(sse);
  }

  @Test
  void extractSseJson_noDataLines_returnsBodyUnchanged() {
    String sse = ": just a comment\n\n";
    assertThat(SseSupport.extractSseJson(sse)).isEqualTo(sse);
  }
}
