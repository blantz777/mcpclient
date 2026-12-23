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
import static org.mockito.Mockito.*;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Tests for {@link McpClientSupport#maintainConnection()} and its backoff helpers. */
class McpClientSupportReconnectTest {

  private final AtomicLong now = new AtomicLong(1_000L);
  private final AtomicInteger factoryCalls = new AtomicInteger();
  private final Deque<Object> factoryResults = new ArrayDeque<>();

  /** Returns (or throws) the next queued result on each call. */
  private final Callable<McpClient> factory =
      () -> {
        factoryCalls.incrementAndGet();
        final Object next = factoryResults.removeFirst();
        if (next instanceof Exception e) {
          throw e;
        }
        return (McpClient) next;
      };

  private McpClient healthy;

  @BeforeEach
  void setUp() {
    healthy = mock(McpClient.class);
  }

  private McpClientSupport support(final McpClient initial) {
    return new McpClientSupport("github", initial, factory, now::get);
  }

  private void advance(final Duration duration) {
    now.addAndGet(duration.toNanos());
  }

  // ── Healthy path ──────────────────────────────────────────────────────────

  @Test
  void healthyClient_pingsAndDoesNotReconnect() {
    final McpClientSupport s = support(healthy);

    assertThat(s.maintainConnection()).isFalse();
    verify(healthy).checkHealth();
    assertThat(factoryCalls).hasValue(0);
    assertThat(s.isAvailable()).isTrue();
  }

  // ── Failure and recovery ──────────────────────────────────────────────────

  @Test
  void failedHealthCheck_closesOldClientAndBuildsNewOne() throws Exception {
    final McpClient broken = mock(McpClient.class);
    doThrow(new RuntimeException("ping timed out")).when(broken).checkHealth();
    final McpClient replacement = mock(McpClient.class);
    when(replacement.listTools()).thenReturn(List.of(tool("t1")));
    factoryResults.add(replacement);
    final McpClientSupport s = support(broken);

    assertThat(s.maintainConnection()).isTrue();

    verify(broken).close();
    assertThat(s.isAvailable()).isTrue();
    assertThat(s.liveStatus()).isEqualTo("up [t1]");
  }

  @Test
  void reconnectFailure_marksUnavailableAndBacksOff() {
    final McpClient broken = mock(McpClient.class);
    doThrow(new RuntimeException("ping timed out")).when(broken).checkHealth();
    factoryResults.add(wrapped400());
    final McpClientSupport s = support(broken);

    assertThat(s.maintainConnection()).isFalse();
    assertThat(s.isAvailable()).isFalse();
    assertThat(s.liveStatus()).isEqualTo("down");

    // Before the 30s backoff elapses nothing is attempted.
    advance(Duration.ofSeconds(29));
    assertThat(s.maintainConnection()).isFalse();
    assertThat(factoryCalls).hasValue(1);

    // Once it elapses a fresh client is built.
    factoryResults.add(healthy);
    advance(Duration.ofSeconds(1));
    assertThat(s.maintainConnection()).isTrue();
    assertThat(factoryCalls).hasValue(2);
    assertThat(s.isAvailable()).isTrue();
  }

  @Test
  void repeatedFailures_doubleTheBackoff() {
    final McpClientSupport s = support(null);
    factoryResults.add(wrapped400());
    factoryResults.add(wrapped400());
    factoryResults.add(healthy);

    s.maintainConnection(); // failure 1 → wait 30s
    advance(Duration.ofSeconds(30));
    s.maintainConnection(); // failure 2 → wait 60s
    advance(Duration.ofSeconds(59));
    assertThat(s.maintainConnection()).isFalse();
    assertThat(factoryCalls).hasValue(2);

    advance(Duration.ofSeconds(1));
    assertThat(s.maintainConnection()).isTrue();
  }

  @Test
  void successfulReconnect_resetsBackoff() {
    final McpClient flaky = mock(McpClient.class);
    doThrow(new RuntimeException("down")).when(flaky).checkHealth();
    final McpClientSupport s = support(null);
    factoryResults.add(wrapped400());
    factoryResults.add(flaky);
    factoryResults.add(wrapped400());

    s.maintainConnection(); // failure 1
    advance(Duration.ofSeconds(30));
    assertThat(s.maintainConnection()).isTrue(); // recovered with the flaky client

    // The next failure starts again at 30s, not 60s.
    s.maintainConnection(); // health check fails, reconnect fails → failure 1 again
    advance(Duration.ofSeconds(29));
    s.maintainConnection();
    assertThat(factoryCalls).hasValue(3);
    factoryResults.add(healthy);
    advance(Duration.ofSeconds(1));
    assertThat(s.maintainConnection()).isTrue(); // due after 30s, not 60s
    assertThat(factoryCalls).hasValue(4);
  }

  @Test
  void unavailableAtStartup_connectsLater() {
    factoryResults.add(healthy);
    final McpClientSupport s = support(null);

    assertThat(s.maintainConnection()).isTrue();
    assertThat(s.isAvailable()).isTrue();
  }

  @Test
  void errorClosingBrokenClient_isIgnored() throws Exception {
    final McpClient broken = mock(McpClient.class);
    doThrow(new RuntimeException("ping failed")).when(broken).checkHealth();
    doThrow(new IllegalStateException("already closed")).when(broken).close();
    factoryResults.add(healthy);
    final McpClientSupport s = support(broken);

    assertThat(s.maintainConnection()).isTrue();
  }

  // ── Non-reconnectable (stdio) clients ─────────────────────────────────────

  @Test
  void noFactory_isNotReconnectableAndIsANoOp() {
    final McpClientSupport s = new McpClientSupport("stdio", healthy, null, now::get);

    assertThat(s.isReconnectable()).isFalse();
    assertThat(s.maintainConnection()).isFalse();
    verifyNoInteractions(healthy);
  }

  @Test
  void withFactory_isReconnectable() {
    assertThat(support(healthy).isReconnectable()).isTrue();
  }

  @Test
  void forHttp_serverDown_isUnavailableButReconnectable() {
    final McpClientSupport s =
        McpClientSupport.forHttp(
            "down", "http://localhost:1", Duration.ofSeconds(2), List.of(), "2025-11-25");

    assertThat(s.isAvailable()).isFalse();
    assertThat(s.isReconnectable()).isTrue();
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  @Test
  void delayAfter_doublesAndCaps() {
    assertThat(ReconnectBackoff.delayAfter(1)).isEqualTo(Duration.ofSeconds(30));
    assertThat(ReconnectBackoff.delayAfter(2)).isEqualTo(Duration.ofSeconds(60));
    assertThat(ReconnectBackoff.delayAfter(5)).isEqualTo(Duration.ofMinutes(8));
    assertThat(ReconnectBackoff.delayAfter(6)).isEqualTo(Duration.ofMinutes(15));
    assertThat(ReconnectBackoff.delayAfter(1_000)).isEqualTo(Duration.ofMinutes(15));
  }

  @Test
  void rootMessage_unwrapsToInnermostCause() {
    assertThat(McpClients.rootMessage(wrapped400()))
        .isEqualTo("RuntimeException: Unexpected status code: 400");
  }

  @Test
  void rootMessage_nullMessage_showsClassOnly() {
    assertThat(McpClients.rootMessage(new ExecutionException(new IllegalStateException())))
        .isEqualTo("IllegalStateException");
  }

  @Test
  void neverConnectedClient_reconnectsWithoutAHealthCheck() {
    factoryResults.add(healthy);
    final McpClientSupport s = support(null);
    try (LogCapture logs = LogCapture.of(McpClientSupport.class)) {
      assertThat(s.maintainConnection()).isTrue();
      assertThat(logs.messages())
          .noneMatch(m -> m.contains("health check failed"))
          .noneMatch(m -> m.contains("closing discarded client"));
    }
  }

  @Test
  void backoff_countsConsecutiveFailuresUntilASuccess() {
    final ReconnectBackoff backoff = new ReconnectBackoff(now::get);
    assertThat(backoff.consecutiveFailures()).isZero();
    backoff.recordFailure();
    backoff.recordFailure();
    assertThat(backoff.consecutiveFailures()).isEqualTo(2);
    backoff.recordSuccess();
    assertThat(backoff.consecutiveFailures()).isZero();
  }

  private static Exception wrapped400() {
    return new RuntimeException(
        "wrapper", new ExecutionException(new RuntimeException("Unexpected status code: 400")));
  }

  private static ToolSpecification tool(final String name) {
    return ToolSpecification.builder().name(name).description("d").build();
  }
}
