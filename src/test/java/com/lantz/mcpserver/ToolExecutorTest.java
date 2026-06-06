package com.lantz.mcpserver;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ToolExecutorTest {

    @Test
    void canBeUsedAsLambda() throws Exception {
        var f = JsonNodeFactory.instance;
        ToolExecutor exec = (args, key) ->
                f.arrayNode().add(f.objectNode().put("type", "text").put("text", key));

        var result = exec.execute(f.objectNode(), "test-key");
        assertThat(result.get(0).path("text").asText()).isEqualTo("test-key");
    }
}
