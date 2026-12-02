package com.lantz.mcpclient;

import java.time.Duration;

/** Stateless helpers for {@link McpClientSupport}. */
final class McpClients {

  private McpClients() {}

  /**
   * Returns the handshake timeout to use for a stdio server.
   *
   * @param startupTimeout the configured timeout; {@code null} or zero means unset
   * @return {@code startupTimeout}, or {@link McpClientSupport#DEFAULT_STARTUP_TIMEOUT} when it is
   *     unset
   */
  static Duration startupTimeoutOrDefault(final Duration startupTimeout) {
    return startupTimeout == null || startupTimeout.isZero()
        ? McpClientSupport.DEFAULT_STARTUP_TIMEOUT
        : startupTimeout;
  }

  /**
   * Returns the message of the innermost cause, which is the useful part of langchain4j's
   * multiply-wrapped exceptions (e.g. {@code "Unexpected status code: 400"}).
   *
   * @param throwable the exception
   * @return the root cause's class and message
   */
  static String rootMessage(final Throwable throwable) {
    Throwable root = throwable;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    final String message = root.getMessage();
    return root.getClass().getSimpleName() + (message != null ? ": " + message : "");
  }
}
