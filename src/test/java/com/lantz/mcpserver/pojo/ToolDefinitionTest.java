package com.lantz.mcpserver.pojo;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolDefinitionTest {

  // ── ToolParameter record ──────────────────────────────────────────────────

  @Test
  void parameter_storesNameAndDescription() {
    var p = new ToolParameter("prompt", "Image description");
    assertAll(
        () -> assertThat(p.name()).isEqualTo("prompt"),
        () -> assertThat(p.description()).isEqualTo("Image description"));
  }

  @Test
  void parameter_equality_basedOnFields() {
    var a = new ToolParameter("x", "desc");
    var b = new ToolParameter("x", "desc");
    var c = new ToolParameter("x", "other");
    assertAll(() -> assertThat(a).isEqualTo(b), () -> assertThat(a).isNotEqualTo(c));
  }

  @Test
  void parameter_toString_containsFields() {
    var p = new ToolParameter("myParam", "my desc");
    assertThat(p.toString()).contains("myParam", "my desc");
  }

  @Test
  void parameter_twoArgConstructor_defaultsToNotOptional() {
    var p = new ToolParameter("prompt", "Image description");
    assertThat(p.optional()).isFalse();
  }

  @Test
  void parameter_threeArgConstructor_setsOptionalFlag() {
    var required = new ToolParameter("prompt", "Image description", false);
    var optional = new ToolParameter("name", "The name to greet", true);
    assertAll(
        () -> assertThat(required.optional()).isFalse(),
        () -> assertThat(optional.optional()).isTrue());
  }

  // ── ToolDefinition.of() factory ───────────────────────────────────────────

  @Test
  void of_returnsInstanceWithCorrectName() {
    var td = ToolDefinition.of("my_tool", "desc", List.of(), p -> false, (a, k) -> null);
    assertThat(td.name()).isEqualTo("my_tool");
  }

  @Test
  void of_returnsInstanceWithCorrectDescription() {
    var td = ToolDefinition.of("t", "Tool description here", List.of(), p -> false, (a, k) -> null);
    assertThat(td.description()).isEqualTo("Tool description here");
  }

  @Test
  void of_returnsInstanceWithCorrectParameters() {
    var params = List.of(new ToolParameter("a", "first"), new ToolParameter("b", "second"));
    var td = ToolDefinition.of("t", "d", params, p -> false, (a, k) -> null);
    assertAll(
        () -> assertThat(td.parameters()).hasSize(2),
        () -> assertThat(td.parameters().get(0).name()).isEqualTo("a"),
        () -> assertThat(td.parameters().get(1).name()).isEqualTo("b"));
  }

  @Test
  void of_returnsInstanceWithEmptyParameters() {
    var td = ToolDefinition.of("t", "d", List.of(), p -> false, (a, k) -> null);
    assertThat(td.parameters()).isEmpty();
  }

  @Test
  void constructor_nullName_throws() {
    assertThatThrownBy(() -> new ToolDefinition(null, "d", List.of(), p -> false, (a, k) -> null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void constructor_nullDescription_throws() {
    assertThatThrownBy(() -> new ToolDefinition("n", null, List.of(), p -> false, (a, k) -> null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void constructor_nullExecutor_throws() {
    assertThatThrownBy(() -> new ToolDefinition("n", "d", List.of(), p -> false, null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void constructor_nullMatcher_throws() {
    assertThatThrownBy(() -> new ToolDefinition("n", "d", List.of(), null, (a, k) -> null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void parameters_isUnmodifiable() {
    var mutableList = new ArrayList<>(List.of(new ToolParameter("p", "d")));
    var td = ToolDefinition.of("t", "d", mutableList, p -> false, (a, k) -> null);
    assertThatThrownBy(() -> td.parameters().add(new ToolParameter("x", "y")))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // ── hasTool() ─────────────────────────────────────────────────────────────

  @Test
  void hasTool_returnsTrueWhenPredicateMatches() {
    var td = ToolDefinition.of("t", "d", List.of(), p -> p.contains("image"), (a, k) -> null);
    assertThat(td.hasTool("create an image")).isTrue();
  }

  @Test
  void hasTool_returnsFalseWhenPredicateDoesNotMatch() {
    var td = ToolDefinition.of("t", "d", List.of(), p -> p.contains("image"), (a, k) -> null);
    assertThat(td.hasTool("what is the weather")).isFalse();
  }

  @Test
  void hasTool_passesPromptVerbatimToPredicate() {
    String[] captured = {null};
    var td =
        ToolDefinition.of(
            "t",
            "d",
            List.of(),
            p -> {
              captured[0] = p;
              return true;
            },
            (a, k) -> null);
    td.hasTool("exact prompt text");
    assertThat(captured[0]).isEqualTo("exact prompt text");
  }

  // ── executeTool() ─────────────────────────────────────────────────────────

  @Test
  void executeTool_invokesExecutorWithCorrectArguments() throws Exception {
    var f = JsonNodeFactory.instance;
    var args = f.objectNode().put("prompt", "test");
    var expected = f.arrayNode().add(f.objectNode().put("type", "text").put("text", "ok"));
    var capturedArgs = new Object[1];
    String[] capturedKey = {null};

    var td =
        ToolDefinition.of(
            "t",
            "d",
            List.of(),
            p -> false,
            (a, k) -> {
              capturedArgs[0] = a;
              capturedKey[0] = k;
              return expected;
            });

    var result = td.executeTool(args, "session-123");
    assertAll(
        () -> assertThat(result).isSameAs(expected),
        () -> assertThat(capturedKey[0]).isEqualTo("session-123"));
  }

  @Test
  void executeTool_propagatesRuntimeException() {
    var td =
        ToolDefinition.of(
            "t",
            "d",
            List.of(),
            p -> false,
            (a, k) -> {
              throw new RuntimeException("generation failed");
            });

    assertThatThrownBy(() -> td.executeTool(JsonNodeFactory.instance.objectNode(), "key"))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("generation failed");
  }

  @Test
  void executeTool_propagatesCheckedException() {
    var td =
        ToolDefinition.of(
            "t",
            "d",
            List.of(),
            p -> false,
            (a, k) -> {
              throw new Exception("checked");
            });

    assertThatThrownBy(() -> td.executeTool(JsonNodeFactory.instance.objectNode(), "key"))
        .isInstanceOf(Exception.class)
        .hasMessage("checked");
  }
}
