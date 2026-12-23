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
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;
import net.blantz.mcp.api.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class McpClientSupportTest {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  @Mock McpClient mockClient;

  /** Build an instance bypassing the static factories via reflection. */
  private McpClientSupport available(String name) throws Exception {
    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class);
    c.setAccessible(true);
    return c.newInstance(name, mockClient);
  }

  private McpClientSupport unavailable(String name) throws Exception {
    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class);
    c.setAccessible(true);
    return c.newInstance(name, null);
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
  void buildToolDefinitions_evictsLangChain4jsCachedListFirst() throws Exception {
    // Ai-router#7: DefaultMcpClient caches its first tool list, so a re-list never saw new tools.
    dev.langchain4j.mcp.client.DefaultMcpClient cached =
        org.mockito.Mockito.mock(dev.langchain4j.mcp.client.DefaultMcpClient.class);
    when(cached.listTools())
        .thenReturn(
            List.of(ToolSpecification.builder().name("revise_pr").description("r").build()));
    McpClientSupport support = new McpClientSupport("ga", cached, () -> cached, System::nanoTime);

    assertThat(support.buildToolDefinitions())
        .extracting(ToolDefinition::name)
        .containsExactly("revise_pr");
    org.mockito.InOrder order = org.mockito.Mockito.inOrder(cached);
    order.verify(cached).evictToolListCache();
    order.verify(cached).listTools();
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
    when(mockClient.executeTool(any()))
        .thenReturn(ToolExecutionResult.builder().resultText("the result").build());
    var result = available("s").executeAsContent("my_tool", F.objectNode());
    assertAll(
        () -> assertThat(result.get(0).path("type").asText()).isEqualTo("text"),
        () -> assertThat(result.get(0).path("text").asText()).isEqualTo("the result"));
  }

  @Test
  void executeAsContent_toleratesNonEmptyMetaAttributes() throws Exception {
    when(mockClient.executeTool(any()))
        .thenReturn(
            ToolExecutionResult.builder()
                .resultText("the result")
                .attributes(java.util.Map.of("progressToken", "abc123"))
                .build());
    var result = available("s").executeAsContent("my_tool", F.objectNode());
    assertThat(result.get(0).path("text").asText()).isEqualTo("the result");
  }

  @Test
  void executeAsContent_prefixesTextWhenResultFlaggedAsError() throws Exception {
    when(mockClient.executeTool(any()))
        .thenReturn(ToolExecutionResult.builder().isError(true).resultText("timed out").build());
    var result = available("s").executeAsContent("my_tool", F.objectNode());
    assertThat(result.get(0).path("text").asText()).isEqualTo("Tool execution failed: timed out");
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

  @Test
  void forStdio_withAStartupTimeout_nullOrZeroMeansTheDefault() {
    for (Duration startup : java.util.Arrays.asList(null, Duration.ZERO, Duration.ofSeconds(1))) {
      var client =
          McpClientSupport.forStdio(
              "bad", List.of("nonexistent-command-xyz"), Duration.ofMillis(500), "1.0.0", startup);
      assertThat(client.isAvailable()).isFalse();
    }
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

  @Test
  void extractJar_repeatedCallsKeepEarlierExtractions() throws Exception {
    // Stale-jar cleanup runs once per JVM, before the first extraction — never between two
    // extractions, which would delete a jar a running subprocess still uses.
    Path first = McpClientSupport.extractJar("/mcp/dummy.jar");
    Path second = McpClientSupport.extractJar("/mcp/dummy.jar");
    assertAll(() -> assertThat(first).exists(), () -> assertThat(second).exists());
  }

  @Test
  void deleteStaleJars_removesOnlyMatchingFiles(@TempDir Path dir) throws Exception {
    Files.createFile(dir.resolve("mcp-111.jar"));
    Files.createFile(dir.resolve("mcp-222.jar"));
    Files.createFile(dir.resolve("other.jar"));
    Files.createFile(dir.resolve("mcp-333.txt"));

    int deleted = StaleJars.delete(dir);

    assertAll(
        () -> assertThat(deleted).isEqualTo(2),
        () -> assertThat(dir.resolve("mcp-111.jar")).doesNotExist(),
        () -> assertThat(dir.resolve("mcp-222.jar")).doesNotExist(),
        () -> assertThat(dir.resolve("other.jar")).exists(),
        () -> assertThat(dir.resolve("mcp-333.txt")).exists());
  }

  @Test
  void deleteStaleJars_skipsEntriesItCannotDelete(@TempDir Path dir) throws Exception {
    // A non-empty directory matching the glob can't be deleted — logged and skipped, not thrown.
    Path stuck = Files.createDirectory(dir.resolve("mcp-dir.jar"));
    Files.createFile(stuck.resolve("inner"));
    Files.createFile(dir.resolve("mcp-ok.jar"));

    assertAll(
        () -> assertThat(StaleJars.delete(dir)).isEqualTo(1), () -> assertThat(stuck).exists());
  }

  @Test
  void deleteStaleJars_missingDirectoryDeletesNothing(@TempDir Path dir) {
    assertThat(StaleJars.delete(dir.resolve("absent"))).isZero();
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
    JsonSchemaElement unknown =
        new JsonSchemaElement() {
          @Override
          public String description() {
            return null;
          }
        };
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
    when(mockClient.executeTool(any()))
        .thenReturn(ToolExecutionResult.builder().resultText("content from server").build());
    ToolSpecification spec = ToolSpecification.builder().name("my_tool").description("d").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    McpClientSupport support = available("s");
    var tools = support.buildToolDefinitions();
    // Call the executor on the built ToolDefinition — exercises line 316 lambda
    var result = tools.getFirst().executeTool(F.objectNode(), "key");
    assertThat(result.get(0).path("text").asText()).isEqualTo("content from server");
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
  void predicateKeywordsMustStartAWord() {
    Predicate<String> p = McpClientSupport.predicateFromName("get_weather_forecast");
    assertThat(p.test("any forecasts for Boston?")).isTrue();
    assertThat(p.test("Weathered paint on the deck")).isTrue();
    assertThat(p.test("the sunweatherfeed app")).isFalse();
    Predicate<String> draw = McpClientSupport.predicateFromName("draw_picture");
    assertThat(draw.test("withdraw money")).isFalse();
    assertThat(draw.test("draw a cat")).isTrue();
  }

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

  @Test
  void predicate_singleGenericKeywordInsufficientForFourKeywordName() {
    // "add_comment_to_pending_review" → keywords {add, comment, pending, review} ("to" skipped)
    // → requires 2 of 4. A single generic word like "review" must not be enough on its own —
    // this is the false-positive pattern that misrouted an unrelated travel message into a
    // GitHub add_comment_to_pending_review call.
    Predicate<String> p = McpClientSupport.predicateFromName("add_comment_to_pending_review");
    assertThat(p.test("Can you review my flight options from Tampa?")).isFalse();
  }

  @Test
  void predicate_twoOfFourKeywordsSufficientForFourKeywordName() {
    Predicate<String> p = McpClientSupport.predicateFromName("add_comment_to_pending_review");
    assertThat(p.test("please add a review comment")).isTrue();
  }

  @Test
  void predicate_majorityRequirementCapsAtThreeForLongNames() {
    // "list_repository_collaborators_and_teams_members" → 5 keywords → required capped at 3,
    // not ceil(5/2)=3 anyway here, but exercises the Math.min(3, ...) cap directly with 6+.
    Predicate<String> p =
        McpClientSupport.predicateFromName("create_or_update_file_in_repository_branch");
    // keywords: create, update, file, repository, branch (5) → required = min(3, 3) = 3
    assertThat(p.test("update the file")).isFalse(); // only 2 of 5 keywords present
    assertThat(p.test("create and update the file in this repository")).isTrue(); // 4 of 5
  }

  @Test
  void predicate_allModeRequiresEveryKeyword() {
    Predicate<String> app = McpClientSupport.predicateFromName("create_app", true);
    Predicate<String> plan = McpClientSupport.predicateFromName("generate_with_plan", true);
    Predicate<String> review = McpClientSupport.predicateFromName("review_file", true);
    assertAll(
        () -> assertThat(app.test("Plan a /health endpoint for a Spring Boot app")).isFalse(),
        () -> assertThat(app.test("create an app called notes")).isTrue(),
        // "with" is skipped, so "plan ... with" no longer counts as two keywords.
        () -> assertThat(plan.test("Plan the migration from Log4j with Logback")).isFalse(),
        () -> assertThat(plan.test("generate the code with a plan first")).isTrue(),
        () -> assertThat(review.test("review this method")).isFalse(),
        () -> assertThat(review.test("review the file Foo.java")).isTrue());
  }

  @Test
  void predicate_withIsASkipWord() {
    // Default mode: generate_with_plan → {generate, plan}, either one is enough.
    Predicate<String> p = McpClientSupport.predicateFromName("generate_with_plan");
    assertAll(
        () -> assertThat(p.test("done with it")).isFalse(),
        () -> assertThat(p.test("a plan")).isTrue());
  }

  @Test
  void buildToolDefinitions_matchAllKeywords() throws Exception {
    ToolSpecification spec = ToolSpecification.builder().name("create_app").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));
    McpClientSupport client = available("s");
    Predicate<String> loose = client.buildToolDefinitions().getFirst()::hasTool;
    client.setMatchAllKeywords(true);
    Predicate<String> strict = client.buildToolDefinitions().getFirst()::hasTool;
    assertAll(
        () -> assertThat(loose.test("a Spring Boot app")).isTrue(),
        () -> assertThat(strict.test("a Spring Boot app")).isFalse(),
        () -> assertThat(strict.test("create an app")).isTrue());
  }

  // ── parseHeaders() ────────────────────────────────────────────────────────

  @Test
  void parseHeaders_nullYieldsEmptyMap() {
    assertThat(McpClientSupport.parseHeaders(null)).isEmpty();
  }

  @Test
  void parseHeaders_parsesNameAndValueTrimmingWhitespace() {
    var headers =
        McpClientSupport.parseHeaders(List.of("X-API-Key:  secret ", "Authorization:Bearer t"));
    assertAll(
        () -> assertThat(headers).hasSize(2),
        () -> assertThat(headers.get("X-API-Key")).isEqualTo("secret"),
        () -> assertThat(headers.get("Authorization")).isEqualTo("Bearer t"));
  }

  @Test
  void parseHeaders_valueMayContainColons() {
    var headers = McpClientSupport.parseHeaders(List.of("X-Url: http://host:8080/path"));
    assertThat(headers.get("X-Url")).isEqualTo("http://host:8080/path");
  }

  @Test
  void parseHeaders_skipsBlankNullAndMalformedEntries() {
    var headers =
        McpClientSupport.parseHeaders(
            java.util.Arrays.asList("", "   ", null, "no-colon-here", ": blank-name", "Good: v"));
    assertAll(
        () -> assertThat(headers).hasSize(1), () -> assertThat(headers.get("Good")).isEqualTo("v"));
  }

  @Test
  void parseHeaders_laterEntryOverridesEarlierSameName() {
    var headers = McpClientSupport.parseHeaders(List.of("X-Key: first", "X-Key: second"));
    assertAll(
        () -> assertThat(headers).hasSize(1),
        () -> assertThat(headers.get("X-Key")).isEqualTo("second"));
  }

  // ── Behaviour pinned down for mutation testing ───────────────────────────

  @Test
  void executeAsContent_logsTheResultsMeta() throws Exception {
    when(mockClient.executeTool(any()))
        .thenReturn(
            ToolExecutionResult.builder()
                .resultText("r")
                .attributes(java.util.Map.of("progressToken", "abc123"))
                .build());
    McpClientSupport support = available("s");
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      support.executeAsContent("my_tool", F.objectNode());
      assertThat(logs.messages(Level.INFO))
          .contains("McpClientSupport[s]: tool='my_tool' _meta={progressToken=abc123}");
    }
  }

  @Test
  void executeAsContent_withoutMetaLogsNone() throws Exception {
    when(mockClient.executeTool(any()))
        .thenReturn(ToolExecutionResult.builder().resultText("r").build());
    McpClientSupport support = available("s");
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      support.executeAsContent("my_tool", F.objectNode());
      assertThat(logs.messages()).noneMatch(m -> m.contains("_meta"));
    }
  }

  @Test
  void liveStatus_whenNeverConnected_attemptsNoCheck() throws Exception {
    McpClientSupport support = unavailable("s");
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      assertThat(support.liveStatus()).isEqualTo("down");
      assertThat(logs.messages()).isEmpty();
    }
  }

  @Test
  void buildToolDefinitions_whenNeverConnected_logsNothing() throws Exception {
    McpClientSupport support = unavailable("s");
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      assertThat(support.buildToolDefinitions()).isEmpty();
      assertThat(logs.messages()).isEmpty();
    }
  }

  @Test
  void close_whenNeverConnected_logsNothing() throws Exception {
    McpClientSupport support = unavailable("s");
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      support.close();
      assertThat(logs.messages()).isEmpty();
    }
  }

  @Test
  void parseHeaders_blankEntriesAreSkippedWithoutAWarning() {
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      assertThat(McpClientSupport.parseHeaders(java.util.Arrays.asList("   ", null, ""))).isEmpty();
      assertThat(logs.messages()).isEmpty();
    }
  }

  @Test
  void parseHeaders_aBlankNameIsReportedAsSuch() {
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      assertThat(McpClientSupport.parseHeaders(List.of(": value", "no colon"))).isEmpty();
      assertThat(logs.messages(Level.WARN))
          .containsExactly(
              "McpClientSupport: ignoring header with blank name: : value",
              "McpClientSupport: ignoring malformed header (no ':'): no colon");
    }
  }

  @Test
  void predicate_allModeWithOnlySkipWordsNeverMatches() {
    Predicate<String> p = McpClientSupport.predicateFromName("get_list", true);
    assertAll(
        () -> assertThat(p.test("get list")).isFalse(), () -> assertThat(p.test("")).isFalse());
  }

  @Test
  void startupTimeoutOrDefault_nullOrZeroMeansTheDefault() {
    assertAll(
        () ->
            assertThat(McpClients.startupTimeoutOrDefault(null))
                .isEqualTo(McpClientSupport.DEFAULT_STARTUP_TIMEOUT),
        () ->
            assertThat(McpClients.startupTimeoutOrDefault(Duration.ZERO))
                .isEqualTo(McpClientSupport.DEFAULT_STARTUP_TIMEOUT),
        () ->
            assertThat(McpClients.startupTimeoutOrDefault(Duration.ofSeconds(7)))
                .isEqualTo(Duration.ofSeconds(7)));
  }

  @Test
  void verified_returnsAClientThatListsItsTools() throws Exception {
    when(mockClient.listTools()).thenReturn(List.of());
    assertThat(McpClientSupport.verified("s", mockClient)).isSameAs(mockClient);
    verify(mockClient, never()).close();
  }

  @Test
  void verified_closesAClientThatCannotListItsTools() throws Exception {
    when(mockClient.listTools()).thenThrow(new IllegalStateException("tools/list failed"));
    assertThatThrownBy(() -> McpClientSupport.verified("s", mockClient))
        .hasMessage("tools/list failed");
    verify(mockClient).close();
  }

  @Test
  void forStdio_connectsToAStdioServer() throws Exception {
    // A real subprocess: a tiny MCP server run from source by this JVM's own java launcher.
    String java = ProcessHandle.current().info().command().orElse("java");
    Path server =
        Path.of(getClass().getResource("/stdio/FakeStdioMcpServer.java").toURI()).toAbsolutePath();
    McpClientSupport support =
        McpClientSupport.forStdio(
            "fake",
            List.of(java, server.toString()),
            Duration.ofSeconds(20),
            "1.0.0",
            Duration.ofSeconds(20));
    try {
      assertThat(support.isAvailable()).isTrue();
      assertThat(support.buildToolDefinitions())
          .extracting(ToolDefinition::name)
          .containsExactly("echo");
    } finally {
      support.close();
    }
  }

  @Test
  void extractJar_firstCallRemovesStaleJars(@TempDir Path dir) throws Exception {
    Path stale = Files.createFile(dir.resolve("mcp-stale.jar"));
    String tmpdir = System.getProperty("java.io.tmpdir");
    staleJarsDone().set(false);
    System.setProperty("java.io.tmpdir", dir.toString());
    try {
      McpClientSupport.extractJar("/mcp/dummy.jar");
      assertThat(stale).doesNotExist();

      Path later = Files.createFile(dir.resolve("mcp-later.jar"));
      McpClientSupport.extractJar("/mcp/dummy.jar"); // once per JVM: not again
      assertThat(later).exists();
    } finally {
      System.setProperty("java.io.tmpdir", tmpdir);
      staleJarsDone().set(true);
    }
  }

  @Test
  void deleteStaleJars_logsOnlyWhenItDeletedSomething(@TempDir Path dir) throws Exception {
    try (LogCapture logs = LogCapture.of(StaleJars.class)) {
      StaleJars.delete(dir);
      assertThat(logs.messages()).isEmpty();

      Files.createFile(dir.resolve("mcp-1.jar"));
      StaleJars.delete(dir);
      assertThat(logs.messages(Level.INFO))
          .containsExactly("StaleJars: deleted 1 stale mcp-*.jar file(s) from " + dir);
    }
  }

  private static java.util.concurrent.atomic.AtomicBoolean staleJarsDone() throws Exception {
    java.lang.reflect.Field done = StaleJars.class.getDeclaredField("DONE");
    done.setAccessible(true);
    return (java.util.concurrent.atomic.AtomicBoolean) done.get(null);
  }
}
