package com.lantz.mcpclient;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.mcpserver.pojo.ToolDefinition;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class ExternalMcpRegistryTest {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  private ExternalMcpRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new ExternalMcpRegistry();
    // Default @Value fields
    ReflectionTestUtils.setField(registry, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(registry, "clientVersion", "1.0.0");
  }

  // ── allToolDefinitions() ──────────────────────────────────────────────────

  @Test
  void allToolDefinitions_emptyBeforeInit() {
    assertThat(registry.allToolDefinitions()).isEmpty();
  }

  @Test
  void allToolDefinitions_returnsUnmodifiableList() {
    assertThatThrownBy(
            () ->
                registry
                    .allToolDefinitions()
                    .add(ToolDefinition.of("t", "d", List.of(), p -> false, (a, k) -> null)))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // ── clients() ─────────────────────────────────────────────────────────────

  @Test
  void clients_emptyBeforeInit() {
    assertThat(registry.clients()).isEmpty();
  }

  @Test
  void clients_returnsUnmodifiableList() {
    assertThatThrownBy(() -> registry.clients().add(null))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // ── init() ────────────────────────────────────────────────────────────────

  @Test
  void init_withDummyJar_addsUnavailableClient() {
    // The test classpath contains /mcp/dummy.jar (not a real MCP server)
    // so the client will be created but unavailable (forStdio connection fails).
    registry.init();
    assertAll(
        () -> assertThat(registry.clients()).hasSize(1),
        () -> assertThat(registry.clients().getFirst().isAvailable()).isFalse(),
        () -> assertThat(registry.allToolDefinitions()).isEmpty());
  }

  @Test
  void init_withNoJars_leavesClientListEmpty() throws Exception {
    PathMatchingResourcePatternResolver mockResolver =
        mock(PathMatchingResourcePatternResolver.class);
    when(mockResolver.getResources(any())).thenReturn(new Resource[0]);
    ReflectionTestUtils.setField(registry, "resourceResolver", mockResolver);

    registry.init();
    assertAll(
        () -> assertThat(registry.clients()).isEmpty(),
        () -> assertThat(registry.allToolDefinitions()).isEmpty());
  }

  @Test
  void init_whenResolverThrows_doesNotCrash() throws Exception {
    PathMatchingResourcePatternResolver mockResolver =
        mock(PathMatchingResourcePatternResolver.class);
    when(mockResolver.getResources(any())).thenThrow(new IOException("disk error"));
    ReflectionTestUtils.setField(registry, "resourceResolver", mockResolver);

    assertAll(
        () -> assertThatCode(() -> registry.init()).doesNotThrowAnyException(),
        () -> assertThat(registry.clients()).isEmpty());
  }

  @Test
  void init_withAvailableClient_registersTools() throws Exception {
    // Subclass that overrides createStdioClient to return a controllable available instance
    McpClientSupport fakeAvailable = makeAvailableWithTool("echo");
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createStdioClient(
              String name, java.util.List<String> cmd, java.time.Duration timeout, String ver) {
            return fakeAvailable;
          }
        };
    ReflectionTestUtils.setField(reg, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(reg, "clientVersion", "1.0.0");

    // Point resolver at our dummy.jar so there's a resource to iterate
    PathMatchingResourcePatternResolver mockResolver =
        mock(PathMatchingResourcePatternResolver.class);
    Resource r = mock(Resource.class);
    when(r.getFilename()).thenReturn("dummy.jar");
    when(mockResolver.getResources(any())).thenReturn(new Resource[] {r});
    ReflectionTestUtils.setField(reg, "resourceResolver", mockResolver);

    reg.init();
    assertAll(
        () -> assertThat(reg.clients()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions().getFirst().name()).isEqualTo("echo"));
  }

  @Test
  void init_whenExtractJarThrows_skipsClientAndContinues() throws Exception {
    // A resource whose filename contains a slash trips up extractJar (bad classpath path)
    Resource badResource = mock(Resource.class);
    when(badResource.getFilename()).thenReturn("bad/name.jar");

    PathMatchingResourcePatternResolver mockResolver =
        mock(PathMatchingResourcePatternResolver.class);
    when(mockResolver.getResources(any())).thenReturn(new Resource[] {badResource});
    ReflectionTestUtils.setField(registry, "resourceResolver", mockResolver);

    assertAll(
        () -> assertThatCode(() -> registry.init()).doesNotThrowAnyException(),
        () -> assertThat(registry.clients()).isEmpty());
  }

  // ── closeAll() ────────────────────────────────────────────────────────────

  @Test
  void closeAll_withNoClients_doesNotThrow() {
    assertThatCode(() -> registry.closeAll()).doesNotThrowAnyException();
  }

  @Test
  void closeAll_closesEachClient() throws Exception {
    McpClientSupport c1 = makeUnavailable("s1");
    McpClientSupport c2 = makeUnavailable("s2");

    @SuppressWarnings("unchecked")
    List<McpClientSupport> clients =
        (List<McpClientSupport>) ReflectionTestUtils.getField(registry, "clients");
    clients.add(c1);
    clients.add(c2);

    // We can only verify no exception since unavailable clients have null McpClient
    assertThatCode(() -> registry.closeAll()).doesNotThrowAnyException();
  }

  // ── buildPromptMessage() ──────────────────────────────────────────────────

  @Test
  void buildPromptMessage_weatherToolReturnsMessage() {
    ToolDefinition tool =
        ToolDefinition.of("get_weather_forecast", "d", List.of(), p -> false, (a, k) -> null);
    var args = F.objectNode().put("location", "Paris");

    String msg = registry.buildPromptMessage(tool, args);
    assertThat(msg).isEqualTo("Weather forecast for Paris");
  }

  @Test
  void buildPromptMessage_unknownToolReturnsNull() {
    ToolDefinition tool =
        ToolDefinition.of("some_other_tool", "d", List.of(), p -> false, (a, k) -> null);
    var args = F.objectNode();

    assertThat(registry.buildPromptMessage(tool, args)).isNull();
  }

  // ── jarBaseName() (private static, tested via reflection) ─────────────────

  @Test
  void jarBaseName_stripsVersionAndExtension() throws Exception {
    Method m =
        ExternalMcpRegistry.class.getDeclaredMethod(
            "jarBaseName", org.springframework.core.io.Resource.class);
    m.setAccessible(true);

    org.springframework.core.io.Resource res = mock(org.springframework.core.io.Resource.class);
    when(res.getFilename()).thenReturn("mcpsample-1.0.0.jar");

    assertThat(m.invoke(null, res)).isEqualTo("mcpsample");
  }

  @Test
  void jarBaseName_returnsUnknownWhenFilenameNull() throws Exception {
    Method m =
        ExternalMcpRegistry.class.getDeclaredMethod(
            "jarBaseName", org.springframework.core.io.Resource.class);
    m.setAccessible(true);

    org.springframework.core.io.Resource res = mock(org.springframework.core.io.Resource.class);
    when(res.getFilename()).thenReturn(null);

    assertThat(m.invoke(null, res)).isEqualTo("unknown");
  }

  @Test
  void jarBaseName_noVersionSegment_stripsExtensionOnly() throws Exception {
    Method m =
        ExternalMcpRegistry.class.getDeclaredMethod(
            "jarBaseName", org.springframework.core.io.Resource.class);
    m.setAccessible(true);

    org.springframework.core.io.Resource res = mock(org.springframework.core.io.Resource.class);
    when(res.getFilename()).thenReturn("myserver.jar");

    assertThat(m.invoke(null, res)).isEqualTo("myserver");
  }

  // ── McpClientAutoConfiguration ────────────────────────────────────────────

  @Test
  void autoConfiguration_createsExternalMcpRegistryBean() {
    McpClientAutoConfiguration config = new McpClientAutoConfiguration();
    ExternalMcpRegistry bean = config.externalMcpRegistry();
    assertThat(bean).isNotNull();
  }

  // ── HTTP server config ────────────────────────────────────────────────────

  @Test
  void init_httpServerDisabled_doesNotCallCreateHttpClient() {
    ReflectionTestUtils.setField(registry, "httpServerEnabled", false);
    ReflectionTestUtils.setField(registry, "httpServerUrl", "http://localhost:9999");
    ReflectionTestUtils.setField(registry, "httpServerName", "test-http");
    ReflectionTestUtils.setField(registry, "httpServerTimeoutSeconds", 30);

    // Override to fail loudly if HTTP factory is called
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              String name, String url, java.time.Duration t) {
            throw new AssertionError("createHttpClient must not be called when disabled");
          }
        };
    ReflectionTestUtils.setField(reg, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(reg, "clientVersion", "1.0.0");
    ReflectionTestUtils.setField(reg, "httpServerEnabled", false);
    ReflectionTestUtils.setField(reg, "httpServerUrl", "http://localhost:9999");
    ReflectionTestUtils.setField(reg, "httpServerName", "test-http");
    ReflectionTestUtils.setField(reg, "httpServerTimeoutSeconds", 30);

    // Replace resolver so no JARs trigger the stdio path
    var mockResolver =
        mock(org.springframework.core.io.support.PathMatchingResourcePatternResolver.class);
    try {
      when(mockResolver.getResources(any()))
          .thenReturn(new org.springframework.core.io.Resource[0]);
    } catch (Exception ignored) {
    }
    ReflectionTestUtils.setField(reg, "resourceResolver", mockResolver);

    assertAll(
        () -> assertThatCode(() -> reg.init()).doesNotThrowAnyException(),
        () -> assertThat(reg.clients()).isEmpty());
  }

  @Test
  void init_httpServerEnabled_emptyUrl_logsWarnAndDoesNotCrash() {
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              String name, String url, java.time.Duration t) {
            throw new AssertionError("Should not reach here with empty URL");
          }
        };
    ReflectionTestUtils.setField(reg, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(reg, "clientVersion", "1.0.0");
    ReflectionTestUtils.setField(reg, "httpServerEnabled", true);
    ReflectionTestUtils.setField(reg, "httpServerUrl", ""); // empty
    ReflectionTestUtils.setField(reg, "httpServerName", "srv");
    ReflectionTestUtils.setField(reg, "httpServerTimeoutSeconds", 30);

    var mockResolver =
        mock(org.springframework.core.io.support.PathMatchingResourcePatternResolver.class);
    try {
      when(mockResolver.getResources(any()))
          .thenReturn(new org.springframework.core.io.Resource[0]);
    } catch (Exception ignored) {
    }
    ReflectionTestUtils.setField(reg, "resourceResolver", mockResolver);

    assertAll(
        () -> assertThatCode(() -> reg.init()).doesNotThrowAnyException(),
        () -> assertThat(reg.clients()).isEmpty());
  }

  @Test
  void init_httpServerEnabled_registersAvailableClient() throws Exception {
    McpClientSupport fakeHttp = makeAvailableWithTool("forecast");
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              String name, String url, java.time.Duration t) {
            return fakeHttp;
          }
        };
    ReflectionTestUtils.setField(reg, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(reg, "clientVersion", "1.0.0");
    ReflectionTestUtils.setField(reg, "httpServerEnabled", true);
    ReflectionTestUtils.setField(reg, "httpServerUrl", "http://localhost:8080");
    ReflectionTestUtils.setField(reg, "httpServerName", "weather-http");
    ReflectionTestUtils.setField(reg, "httpServerTimeoutSeconds", 30);

    var mockResolver =
        mock(org.springframework.core.io.support.PathMatchingResourcePatternResolver.class);
    when(mockResolver.getResources(any())).thenReturn(new org.springframework.core.io.Resource[0]);
    ReflectionTestUtils.setField(reg, "resourceResolver", mockResolver);

    reg.init();

    assertAll(
        () -> assertThat(reg.clients()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions().getFirst().name()).isEqualTo("forecast"));
  }

  @Test
  void init_httpServerEnabled_unavailableClientNotAddedToTools() throws Exception {
    McpClientSupport unavailable = makeUnavailable("http-srv");
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              String name, String url, java.time.Duration t) {
            return unavailable;
          }
        };
    ReflectionTestUtils.setField(reg, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(reg, "clientVersion", "1.0.0");
    ReflectionTestUtils.setField(reg, "httpServerEnabled", true);
    ReflectionTestUtils.setField(reg, "httpServerUrl", "http://localhost:8080");
    ReflectionTestUtils.setField(reg, "httpServerName", "http-srv");
    ReflectionTestUtils.setField(reg, "httpServerTimeoutSeconds", 30);

    var mockResolver =
        mock(org.springframework.core.io.support.PathMatchingResourcePatternResolver.class);
    when(mockResolver.getResources(any())).thenReturn(new org.springframework.core.io.Resource[0]);
    ReflectionTestUtils.setField(reg, "resourceResolver", mockResolver);

    reg.init();

    assertAll(
        () -> assertThat(reg.clients()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions()).isEmpty());
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private static McpClientSupport makeUnavailable(String name) throws Exception {
    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class, boolean.class);
    c.setAccessible(true);
    return c.newInstance(name, null, false);
  }

  /** Makes an available McpClientSupport backed by a mock McpClient that advertises one tool. */
  private static McpClientSupport makeAvailableWithTool(String toolName) throws Exception {
    McpClient mockClient = mock(McpClient.class);
    ToolSpecification spec = ToolSpecification.builder().name(toolName).description("desc").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    Constructor<McpClientSupport> c =
        McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class, boolean.class);
    c.setAccessible(true);
    return c.newInstance("server", mockClient, true);
  }
}
