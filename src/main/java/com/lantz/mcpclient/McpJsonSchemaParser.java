package com.lantz.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts an MCP tool's JSON {@code inputSchema} (as returned over the HTTP transport) into a
 * langchain4j {@link ToolSpecification}.
 */
final class McpJsonSchemaParser {

  private McpJsonSchemaParser() {}

  /**
   * Builds a {@link ToolSpecification} from a raw MCP {@code tools/list} tool node.
   *
   * @param tool a single tool object from the {@code result.tools} array
   * @return the corresponding tool specification
   */
  static ToolSpecification toToolSpec(final JsonNode tool) {
    return ToolSpecification.builder()
        .name(tool.path("name").asText())
        .description(tool.path("description").asText(""))
        .parameters(parseSchema(tool.path("inputSchema")))
        .build();
  }

  private static JsonObjectSchema parseSchema(final JsonNode schema) {
    final JsonObjectSchema result;
    if (schema.isMissingNode() || schema.isNull()) {
      result = JsonObjectSchema.builder().build();
    } else {
      final Map<String, JsonSchemaElement> props = new LinkedHashMap<>();
      schema
          .path("properties")
          .fields()
          .forEachRemaining(e -> props.put(e.getKey(), parseElement(e.getValue())));
      final List<String> required = new ArrayList<>();
      schema.path("required").forEach(r -> required.add(r.asText()));
      result = JsonObjectSchema.builder().addProperties(props).required(required).build();
    }
    return result;
  }

  private static JsonSchemaElement parseElement(final JsonNode node) {
    final String desc = node.path("description").asText("");
    return switch (node.path("type").asText("string")) {
      case "integer" -> JsonIntegerSchema.builder().description(desc).build();
      case "number" -> JsonNumberSchema.builder().description(desc).build();
      case "boolean" -> JsonBooleanSchema.builder().description(desc).build();
      case "array" ->
          JsonArraySchema.builder()
              .description(desc)
              .items(JsonStringSchema.builder().build())
              .build();
      default -> JsonStringSchema.builder().description(desc).build();
    };
  }
}
