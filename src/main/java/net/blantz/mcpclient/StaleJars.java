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

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Removes {@code mcp-*.jar} files that earlier JVMs left in the temp directory.
 *
 * <p>{@link McpClientSupport#extractJar} copies each bundled MCP server jar to a {@code mcp-*.jar}
 * temp file and marks it {@code deleteOnExit}, which only works on a normal JVM exit: a killed or
 * crashed JVM leaves the file behind (~24 MB each for the bundled mcpsample). {@link #removeOnce()}
 * runs at most once per JVM, before its first extraction, so a jar this JVM extracted is never
 * deleted out from under the subprocess that runs it.
 */
final class StaleJars {

  private static final Logger log = LoggerFactory.getLogger(StaleJars.class);

  /** File-name glob of the temp files {@link McpClientSupport#extractJar} creates. */
  static final String GLOB = "mcp-*.jar";

  /** Set once this JVM has cleaned the temp directory. */
  private static final AtomicBoolean DONE = new AtomicBoolean();

  private StaleJars() {}

  /** Deletes stale jars from {@code java.io.tmpdir} on the first call in this JVM; no-op after. */
  static void removeOnce() {
    if (DONE.compareAndSet(false, true)) {
      delete(Path.of(System.getProperty("java.io.tmpdir")));
    }
  }

  /**
   * Deletes {@value #GLOB} files in {@code dir}, logging (not throwing) on failure — a leftover jar
   * is only wasted disk space, never a reason to fail startup.
   *
   * @param dir the directory to clean, normally {@code java.io.tmpdir}
   * @return the number of files deleted
   */
  static int delete(final Path dir) {
    int deleted = 0;
    try (DirectoryStream<Path> stale = Files.newDirectoryStream(dir, GLOB)) {
      for (final Path jar : stale) {
        try {
          Files.delete(jar);
          deleted++;
        } catch (IOException e) {
          log.warn("StaleJars: could not delete {} — {}", jar, e.getMessage());
        }
      }
    } catch (IOException e) {
      log.warn("StaleJars: could not scan {} — {}", dir, e.getMessage());
    }
    if (deleted > 0) {
      log.info("StaleJars: deleted {} stale {} file(s) from {}", deleted, GLOB, dir);
    }
    return deleted;
  }
}
