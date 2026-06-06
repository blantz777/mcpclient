# TODO

## Move application-specific prompt logic out of ExternalMcpRegistry

`ExternalMcpRegistry.buildPromptMessage()` currently contains a hard-coded switch over
external tool names to produce natural-language slash-command messages:

```java
// ExternalMcpRegistry.java
public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
    // TODO: application-specific switch — move this logic to the consuming application
    return switch (tool.name()) {
        case "get_weather_forecast" ->
                "Weather forecast for " + args.path("location").asText();
        default -> null;
    };
}
```

This is wrong for a library: the mapping from tool name to human-readable message is
deployment-specific. A library used by multiple applications cannot know which tools
those applications will expose or what messages make sense for each one.

**What to do:**

Override or replace `buildPromptMessage` in the consuming application. In the
Ai-router project, the natural place is `ClusterConfig`, which already implements
`LocalConfig.buildPromptMessage()`:

```java
// ClusterConfig.java (Ai-router)
@Override
public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
    return switch (tool.name()) {
        case "get_weather_forecast" ->
                "Weather forecast for " + args.path("location").asText();
        default -> null;   // fall back to McpToolProvider generic default
    };
}
```

Once the consuming application owns the switch, remove the `case` entries from
`ExternalMcpRegistry.buildPromptMessage()` so that it always returns `null` (or
delete the method body entirely and let callers supply their own logic via subclass
or a configurable `Function<ToolDefinition, String>` injected at construction time).
