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
import java.util.function.LongSupplier;

/**
 * Exponential backoff schedule for {@link McpClientSupport#maintainConnection()}: 30s after the
 * first failure, doubling on each further failure, capped at 15 minutes, and reset by a success.
 *
 * <p>Not thread-safe; the owner serialises access.
 */
final class ReconnectBackoff {

  /** Delay after the first failure. */
  static final Duration INITIAL = Duration.ofSeconds(30);

  /** Upper bound, so a long outage is still retried at least this often. */
  static final Duration MAX = Duration.ofMinutes(15);

  private final LongSupplier nanoClock;
  private int consecutiveFailures;
  private long nextAttemptNanos;

  /**
   * Creates a schedule whose first attempt is due immediately.
   *
   * @param nanoClock monotonic time source, in nanoseconds
   */
  ReconnectBackoff(final LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
    this.nextAttemptNanos = nanoClock.getAsLong();
  }

  /**
   * Returns whether the next attempt is due.
   *
   * @return {@code true} if no backoff is pending
   */
  boolean isDue() {
    return nanoClock.getAsLong() - nextAttemptNanos >= 0;
  }

  /**
   * Returns the number of failures since the last success.
   *
   * @return consecutive failure count
   */
  int consecutiveFailures() {
    return consecutiveFailures;
  }

  /**
   * Records a failed attempt and schedules the next one.
   *
   * @return the delay until the next attempt is due
   */
  Duration recordFailure() {
    consecutiveFailures++;
    final Duration delay = delayAfter(consecutiveFailures);
    nextAttemptNanos = nanoClock.getAsLong() + delay.toNanos();
    return delay;
  }

  /** Records a successful attempt, resetting the schedule. */
  void recordSuccess() {
    consecutiveFailures = 0;
    nextAttemptNanos = nanoClock.getAsLong();
  }

  /**
   * Returns the delay after the given number of consecutive failures: 30s, 60s, 120s, … capped at
   * {@link #MAX}.
   *
   * @param failures consecutive failures so far, at least 1
   * @return the backoff delay
   */
  static Duration delayAfter(final int failures) {
    final int doublings = Math.min(failures - 1, 16);
    return Duration.ofSeconds(Math.min(INITIAL.toSeconds() << doublings, MAX.toSeconds()));
  }
}
