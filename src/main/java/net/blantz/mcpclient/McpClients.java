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
