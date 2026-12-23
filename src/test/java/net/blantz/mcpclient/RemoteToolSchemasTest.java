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

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import net.blantz.mcp.api.ToolParameter;
import org.junit.jupiter.api.Test;

class RemoteToolSchemasTest {

  @Test
  void parameterTypesFollowTheRemoteSchema() {
    final JsonObjectSchema schema =
        JsonObjectSchema.builder()
            .addStringProperty("s", "a string")
            .addIntegerProperty("i", "an integer")
            .addNumberProperty("n", "a number")
            .addBooleanProperty("b", "a flag")
            .addEnumProperty("e", List.of("x", "y"))
            .required("s", "i")
            .build();
    final Map<String, ToolParameter> params =
        RemoteToolSchemas.parameters(
                ToolSpecification.builder().name("t").parameters(schema).build())
            .stream()
            .collect(Collectors.toMap(ToolParameter::name, Function.identity()));
    assertThat(params.get("s").type()).isEqualTo(ToolParameter.Type.STRING);
    assertThat(params.get("i").type()).isEqualTo(ToolParameter.Type.INTEGER);
    assertThat(params.get("n").type()).isEqualTo(ToolParameter.Type.NUMBER);
    assertThat(params.get("b").type()).isEqualTo(ToolParameter.Type.BOOLEAN);
    assertThat(params.get("e").type()).isEqualTo(ToolParameter.Type.STRING);
    assertThat(params.get("s").optional()).isFalse();
    assertThat(params.get("b").optional()).isTrue();
  }
}
