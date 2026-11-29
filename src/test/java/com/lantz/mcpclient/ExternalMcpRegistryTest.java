package com.lantz.mcpclient;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.mcp.api.ToolDefinition;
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
    // so the client will be created but unavailable (forStdio connection fails). Its process dies
    // at once, so nothing answers the handshake: a 1-second startup timeout instead of 2 × 30 s.
    ReflectionTestUtils.setField(registry, "startupTimeoutSeconds", 1);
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

  // ── HTTP server config (mcp.http.servers[*]) ──────────────────────────────

  @Test
  void init_httpServerDisabled_doesNotCallCreateHttpClient() {
    ExternalMcpRegistry reg =
        newHttpRegistry(
            (name, url, timeout, headers) -> {
              throw new AssertionError("createHttpClient must not be called when disabled");
            });
    McpHttpProperties.Server disabled = serverSpec("test-http", "http://localhost:9999");
    disabled.setEnabled(false);
    ReflectionTestUtils.setField(reg, "httpProperties", httpProps(disabled));

    assertAll(
        () -> assertThatCode(reg::init).doesNotThrowAnyException(),
        () -> assertThat(reg.clients()).isEmpty());
  }

  @Test
  void init_httpServerEmptyUrl_logsWarnAndDoesNotCrash() {
    ExternalMcpRegistry reg =
        newHttpRegistry(
            (name, url, timeout, headers) -> {
              throw new AssertionError("Should not reach here with empty URL");
            });
    ReflectionTestUtils.setField(reg, "httpProperties", httpProps(serverSpec("srv", "")));

    assertAll(
        () -> assertThatCode(reg::init).doesNotThrowAnyException(),
        () -> assertThat(reg.clients()).isEmpty());
  }

  @Test
  void init_httpServerEnabled_registersAvailableClient() throws Exception {
    McpClientSupport fakeHttp = makeAvailableWithTool("forecast");
    ExternalMcpRegistry reg = newHttpRegistry((name, url, timeout, headers) -> fakeHttp);
    ReflectionTestUtils.setField(
        reg, "httpProperties", httpProps(serverSpec("weather-http", "http://localhost:8080")));

    reg.init();

    assertAll(
        () -> assertThat(reg.clients()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions().getFirst().name()).isEqualTo("forecast"));
  }

  @Test
  void init_httpServerEnabled_unavailableClientNotAddedToTools() throws Exception {
    McpClientSupport unavailable = makeUnavailable("http-srv");
    ExternalMcpRegistry reg = newHttpRegistry((name, url, timeout, headers) -> unavailable);
    ReflectionTestUtils.setField(
        reg, "httpProperties", httpProps(serverSpec("http-srv", "http://localhost:8080")));

    reg.init();

    assertAll(
        () -> assertThat(reg.clients()).hasSize(1),
        () -> assertThat(reg.allToolDefinitions()).isEmpty());
  }

  @Test
  void init_httpServerEnabled_passesHeadersAndInheritsGlobalTimeout() throws Exception {
    java.util.concurrent.atomic.AtomicReference<List<String>> capturedHeaders =
        new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicReference<java.time.Duration> capturedTimeout =
        new java.util.concurrent.atomic.AtomicReference<>();
    McpClientSupport fakeHttp = makeAvailableWithTool("forecast");
    ExternalMcpRegistry reg =
        newHttpRegistry(
            (name, url, timeout, headers) -> {
              capturedHeaders.set(headers);
              capturedTimeout.set(timeout);
              return fakeHttp;
            });
    McpHttpProperties.Server spec = serverSpec("weather-http", "http://localhost:8080");
    spec.setHeaders(List.of("X-API-Key: secret", "Authorization: Bearer t"));
    // no timeout set → inherits toolTimeoutSeconds (90)
    ReflectionTestUtils.setField(reg, "httpProperties", httpProps(spec));

    reg.init();

    assertAll(
        () ->
            assertThat(capturedHeaders.get())
                .containsExactly("X-API-Key: secret", "Authorization: Bearer t"),
        () -> assertThat(capturedTimeout.get()).isEqualTo(java.time.Duration.ofSeconds(90)));
  }

  @Test
  void init_multipleHttpServers_connectsEachEnabledWithItsOwnTimeout() throws Exception {
    McpClientSupport c1 = makeAvailableWithTool("tool1");
    McpClientSupport c2 = makeAvailableWithTool("tool2");
    java.util.Map<String, java.time.Duration> seenTimeouts = new java.util.LinkedHashMap<>();
    ExternalMcpRegistry reg =
        newHttpRegistry(
            (name, url, timeout, headers) -> {
              seenTimeouts.put(name, timeout);
              return "one".equals(name) ? c1 : c2;
            });

    McpHttpProperties.Server one = serverSpec("one", "http://localhost:8081");
    one.setTimeoutSeconds(30); // explicit
    McpHttpProperties.Server two = serverSpec("two", "http://localhost:8082"); // inherits 90
    McpHttpProperties.Server off = serverSpec("three", "http://localhost:8083");
    off.setEnabled(false); // skipped
    ReflectionTestUtils.setField(reg, "httpProperties", httpProps(one, two, off));

    reg.init();

    assertAll(
        () -> assertThat(reg.clients()).hasSize(2),
        () ->
            assertThat(reg.allToolDefinitions())
                .extracting(ToolDefinition::name)
                .containsExactlyInAnyOrder("tool1", "tool2"),
        () -> assertThat(seenTimeouts).doesNotContainKey("three"),
        () -> assertThat(seenTimeouts.get("one")).isEqualTo(java.time.Duration.ofSeconds(30)),
        () -> assertThat(seenTimeouts.get("two")).isEqualTo(java.time.Duration.ofSeconds(90)));
  }

  // ── HTTP health check / reconnect ─────────────────────────────────────────

  @Test
  void init_passesProtocolVersionToCreateHttpClient() {
    final String[] seen = new String[1];
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              String name,
              String url,
              java.time.Duration timeout,
              List<String> headers,
              String protocolVersion) {
            seen[0] = protocolVersion;
            return reconnectable("gh", mock(McpClient.class), false, () -> null);
          }
        };
    stubNoStdio(reg);
    McpHttpProperties.Server spec = serverSpec("gh", "https://example.invalid");
    spec.setProtocolVersion("2025-11-25");
    McpHttpProperties props = httpProps(spec);
    props.setHealthCheckIntervalSeconds(0);
    ReflectionTestUtils.setField(reg, "httpProperties", props);

    reg.init();

    assertThat(seen[0]).isEqualTo("2025-11-25");
    assertThat(spec.getProtocolVersion()).isEqualTo("2025-11-25");
  }

  @Test
  void init_passesKeywordMatchToTheClient() {
    final McpClientSupport[] created = new McpClientSupport[1];
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              String name,
              String url,
              java.time.Duration timeout,
              List<String> headers,
              String protocolVersion) {
            created[0] = reconnectable("ga", mock(McpClient.class), false, () -> null);
            return created[0];
          }
        };
    stubNoStdio(reg);
    McpHttpProperties.Server spec = serverSpec("ga", "https://example.invalid");
    spec.setKeywordMatch("all");
    McpHttpProperties props = httpProps(spec);
    props.setHealthCheckIntervalSeconds(0);
    ReflectionTestUtils.setField(reg, "httpProperties", props);

    reg.init();

    assertThat(ReflectionTestUtils.getField(created[0], "matchAllKeywords")).isEqualTo(true);
  }

  @Test
  void maintainConnections_registersToolsWhenServerFirstConnects() throws Exception {
    McpClient late = mock(McpClient.class);
    when(late.listTools())
        .thenReturn(
            List.of(ToolSpecification.builder().name("search_code").description("d").build()));
    McpClientSupport client = reconnectable("gh", null, false, () -> late);
    ExternalMcpRegistry reg = newHttpRegistry((name, url, timeout, headers) -> client);
    ReflectionTestUtils.setField(
        reg, "httpProperties", httpProps(serverSpec("gh", "https://example.invalid")));
    reg.init();
    assertThat(reg.allToolDefinitions()).isEmpty();
    final int[] changes = {0};
    reg.addToolsChangedListener(() -> changes[0]++);
    reg.addToolsChangedListener(
        () -> {
          throw new IllegalStateException("listener failed"); // logged, not propagated
        });

    reg.maintainConnections();
    reg.maintainConnections(); // already registered — not added twice

    assertThat(reg.allToolDefinitions())
        .extracting(ToolDefinition::name)
        .containsExactly("search_code");
    assertThat(changes[0]).isEqualTo(1); // told once, when the tools were added
    reg.closeAll();
  }

  @Test
  void maintainConnections_aConnectedServersNewToolIsPickedUp() throws Exception {
    // Ai-router#7: git-agent restarted with a new tool, but its session was recovered, so the
    // router never saw a reconnect and kept the old list.
    McpClient server = mock(McpClient.class);
    when(server.listTools())
        .thenReturn(
            List.of(ToolSpecification.builder().name("search_code").description("d").build()))
        .thenReturn(
            List.of(ToolSpecification.builder().name("search_code").description("d").build()))
        .thenReturn(
            List.of(
                ToolSpecification.builder().name("search_code").description("d").build(),
                ToolSpecification.builder().name("revise_pr").description("r").build()))
        .thenThrow(new RuntimeException("listing failed"));
    McpClientSupport client = reconnectable("ga", server, true, () -> server);
    ExternalMcpRegistry reg = newHttpRegistry((name, url, timeout, headers) -> client);
    McpHttpProperties props = httpProps(serverSpec("ga", "https://example.invalid"));
    props.setHealthCheckIntervalSeconds(0);
    ReflectionTestUtils.setField(reg, "httpProperties", props);
    reg.init();
    final int[] changes = {0};
    reg.addToolsChangedListener(() -> changes[0]++);

    reg.maintainConnections(); // the same list: nothing to tell
    assertThat(changes[0]).isZero();
    reg.maintainConnections(); // a new tool
    assertThat(reg.allToolDefinitions())
        .extracting(ToolDefinition::name)
        .containsExactlyInAnyOrder("search_code", "revise_pr");
    assertThat(changes[0]).isEqualTo(1);
    reg.maintainConnections(); // a failed listing keeps what is known
    assertThat(reg.allToolDefinitions()).hasSize(2);
    assertThat(changes[0]).isEqualTo(1);
    reg.closeAll();
  }

  @Test
  void maintainConnections_reconnectOfKnownServer_doesNotDuplicateTools() throws Exception {
    McpClient first = mock(McpClient.class);
    when(first.listTools())
        .thenReturn(
            List.of(ToolSpecification.builder().name("search_code").description("d").build()));
    doThrow(new RuntimeException("down")).when(first).checkHealth();
    McpClient second = mock(McpClient.class);
    McpClientSupport client = reconnectable("gh", first, true, () -> second);
    ExternalMcpRegistry reg = newHttpRegistry((name, url, timeout, headers) -> client);
    McpHttpProperties props = httpProps(serverSpec("gh", "https://example.invalid"));
    props.setHealthCheckIntervalSeconds(0);
    ReflectionTestUtils.setField(reg, "httpProperties", props);
    reg.init();

    reg.maintainConnections();

    assertThat(reg.allToolDefinitions()).hasSize(1);
  }

  @Test
  void maintainConnections_skipsStdioAndSwallowsErrors() throws Exception {
    McpClientSupport stdio = new McpClientSupport("stdio", null, false, null, System::nanoTime);
    McpClientSupport throwing = mock(McpClientSupport.class);
    when(throwing.isReconnectable()).thenReturn(true);
    when(throwing.name()).thenReturn("bad");
    when(throwing.maintainConnection()).thenThrow(new IllegalStateException("boom"));
    @SuppressWarnings("unchecked")
    List<McpClientSupport> clients =
        (List<McpClientSupport>) ReflectionTestUtils.getField(registry, "clients");
    clients.add(stdio);
    clients.add(throwing);

    assertThatCode(registry::maintainConnections).doesNotThrowAnyException();
  }

  @Test
  void startHealthChecks_noReconnectableClients_doesNotStartThread() {
    registry.startHealthChecks(30);
    assertThat(ReflectionTestUtils.getField(registry, "healthChecker")).isNull();
  }

  @Test
  void startHealthChecks_disabledInterval_doesNotStartThread() {
    @SuppressWarnings("unchecked")
    List<McpClientSupport> clients =
        (List<McpClientSupport>) ReflectionTestUtils.getField(registry, "clients");
    clients.add(reconnectable("gh", null, false, () -> null));

    registry.startHealthChecks(0);

    assertThat(ReflectionTestUtils.getField(registry, "healthChecker")).isNull();
  }

  @Test
  void startHealthChecks_startsDaemonAndCloseAllStopsIt() {
    @SuppressWarnings("unchecked")
    List<McpClientSupport> clients =
        (List<McpClientSupport>) ReflectionTestUtils.getField(registry, "clients");
    clients.add(reconnectable("gh", null, false, () -> null));

    registry.startHealthChecks(3600);
    java.util.concurrent.ScheduledExecutorService checker =
        (java.util.concurrent.ScheduledExecutorService)
            ReflectionTestUtils.getField(registry, "healthChecker");
    assertThat(checker).isNotNull();

    registry.closeAll();
    assertThat(checker.isShutdown()).isTrue();
  }

  @Test
  void httpProperties_healthCheckIntervalDefaultsTo30() {
    assertThat(new McpHttpProperties().getHealthCheckIntervalSeconds()).isEqualTo(30);
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  /** Functional shape of the protected {@code createHttpClient} factory, for test overrides. */
  @FunctionalInterface
  private interface HttpClientFactory {
    McpClientSupport create(
        String name, String url, java.time.Duration timeout, List<String> headers);
  }

  /**
   * Builds a registry whose {@code createHttpClient} delegates to {@code factory}, with the stdio
   * scan stubbed to find no JARs and the standard {@code @Value} defaults applied.
   */
  private static ExternalMcpRegistry newHttpRegistry(final HttpClientFactory factory) {
    ExternalMcpRegistry reg =
        new ExternalMcpRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              String name,
              String url,
              java.time.Duration timeout,
              List<String> headers,
              String protocolVersion) {
            return factory.create(name, url, timeout, headers);
          }
        };
    ReflectionTestUtils.setField(reg, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(reg, "clientVersion", "1.0.0");
    PathMatchingResourcePatternResolver mockResolver =
        mock(PathMatchingResourcePatternResolver.class);
    try {
      when(mockResolver.getResources(any())).thenReturn(new Resource[0]);
    } catch (IOException ignored) {
      // mock never throws
    }
    ReflectionTestUtils.setField(reg, "resourceResolver", mockResolver);
    return reg;
  }

  private static McpHttpProperties httpProps(final McpHttpProperties.Server... servers) {
    McpHttpProperties props = new McpHttpProperties();
    props.setServers(new java.util.ArrayList<>(List.of(servers)));
    return props;
  }

  private static McpHttpProperties.Server serverSpec(final String name, final String url) {
    McpHttpProperties.Server spec = new McpHttpProperties.Server();
    spec.setName(name);
    spec.setUrl(url);
    return spec;
  }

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

  private static McpClientSupport reconnectable(
      String name,
      McpClient initial,
      boolean available,
      java.util.concurrent.Callable<McpClient> factory) {
    return new McpClientSupport(name, initial, available, factory, System::nanoTime);
  }

  private static void stubNoStdio(ExternalMcpRegistry reg) {
    ReflectionTestUtils.setField(reg, "toolTimeoutSeconds", 90);
    ReflectionTestUtils.setField(reg, "clientVersion", "1.0.0");
    PathMatchingResourcePatternResolver mockResolver =
        mock(PathMatchingResourcePatternResolver.class);
    try {
      when(mockResolver.getResources(any())).thenReturn(new Resource[0]);
    } catch (IOException ignored) {
      // mock never throws
    }
    ReflectionTestUtils.setField(reg, "resourceResolver", mockResolver);
  }
}
