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

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.blantz.mcp.api.ToolParameter;
import org.jspecify.annotations.Nullable;

/** Converts a remote tool's LangChain4j {@link ToolSpecification} into {@link ToolParameter}s. */
final class RemoteToolSchemas {

  private RemoteToolSchemas() {}

  /**
   * Extracts {@link ToolParameter} instances from a {@link ToolSpecification}.
   *
   * <p>Uses {@link ToolSpecification#parameters()} which returns a {@link JsonObjectSchema}. Each
   * entry in {@code properties()} is a {@link JsonSchemaElement} subtype; the description is read
   * via a pattern switch since {@code JsonSchemaElement} itself does not declare a {@code
   * description()} method. A property not present in {@link JsonObjectSchema#required()} is marked
   * {@link ToolParameter#optional()} — both transports (stdio and Streamable HTTP, both
   * langchain4j-mcp's own schema parsing) populate {@code required()} from the remote server's raw
   * {@code inputSchema.required} array, so this reflects the external tool's real optionality
   * rather than assuming every parameter is mandatory.
   *
   * @param spec the tool specification from the remote server
   * @return an unmodifiable list of parameters; empty if the spec has no schema
   */
  static List<ToolParameter> parameters(final ToolSpecification spec) {
    final JsonObjectSchema schema = spec.parameters();
    final List<ToolParameter> result;
    if (schema == null || schema.properties() == null) {
      result = List.of();
    } else {
      // Never null: langchain4j's schema builder defaults it to an empty list.
      final List<String> required = schema.required();
      final List<ToolParameter> mutable = new ArrayList<>();
      for (final Map.Entry<String, JsonSchemaElement> entry : schema.properties().entrySet()) {
        final String name = entry.getKey();
        final String desc = descriptionOf(entry.getValue());
        mutable.add(
            new ToolParameter(
                name,
                desc != null ? desc : "",
                !required.contains(name),
                typeOf(entry.getValue())));
      }
      result = List.copyOf(mutable);
    }
    return result;
  }

  /**
   * The parameter type for a remote schema element. Arrays, enums and objects are passed through as
   * strings, which is how this library has always relayed them.
   *
   * @param element a schema element from {@link JsonObjectSchema#properties()}
   * @return the matching {@link ToolParameter.Type}
   */
  private static ToolParameter.Type typeOf(final JsonSchemaElement element) {
    return switch (element) {
      case JsonIntegerSchema _ -> ToolParameter.Type.INTEGER;
      case JsonNumberSchema _ -> ToolParameter.Type.NUMBER;
      case JsonBooleanSchema _ -> ToolParameter.Type.BOOLEAN;
      default -> ToolParameter.Type.STRING;
    };
  }

  /**
   * Extracts the {@code description} from any {@link JsonSchemaElement} subtype. Every known
   * concrete type exposes {@code description()}, but the interface itself does not declare the
   * method, so a pattern switch is required.
   *
   * @param element a schema element from {@link JsonObjectSchema#properties()}
   * @return the description string, or {@code null} if the type is unrecognized
   */
  private static @Nullable String descriptionOf(final JsonSchemaElement element) {
    return switch (element) {
      case JsonStringSchema stringSchema -> stringSchema.description();
      case JsonNumberSchema numberSchema -> numberSchema.description();
      case JsonIntegerSchema integerSchema -> integerSchema.description();
      case JsonBooleanSchema booleanSchema -> booleanSchema.description();
      case JsonArraySchema arraySchema -> arraySchema.description();
      case JsonEnumSchema enumSchema -> enumSchema.description();
      case JsonObjectSchema objectSchema -> objectSchema.description();
      default -> null;
    };
  }
}
