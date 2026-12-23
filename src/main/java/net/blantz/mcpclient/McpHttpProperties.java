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

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Binds {@code mcp.http.servers[*]} — the list of external HTTP MCP servers the {@link
 * ExternalMcpRegistry} connects to at startup. Replaces the former singular {@code
 * mcp.http.server.*} properties, allowing any number of HTTP MCP servers to be configured.
 *
 * <p>Example ({@code application.properties}):
 *
 * <pre>
 * mcp.http.servers[0].name=github
 * mcp.http.servers[0].url=https://api.githubcopilot.com
 * mcp.http.servers[0].timeout-seconds=30
 * mcp.http.servers[0].protocol-version=2025-11-25
 * mcp.http.servers[0].headers[0]=Authorization: Bearer ${GITHUB_MCP_TOKEN}
 *
 * mcp.http.servers[1].name=mcpsample
 * mcp.http.servers[1].url=http://localhost:8090
 * mcp.http.servers[1].headers[0]=X-API-Key: my-secret-key
 * mcp.http.servers[1].keyword-match=all
 * </pre>
 *
 * <p>An empty list (the default) means no HTTP MCP servers are connected.
 */
@ConfigurationProperties(prefix = "mcp.http")
@SuppressWarnings("PMD.DataClass")
public class McpHttpProperties {

  /** Creates an empty properties holder; Spring populates it from {@code mcp.http.*}. */
  public McpHttpProperties() {}

  private List<Server> servers = new ArrayList<>();
  private int healthCheckIntervalSeconds = 30;

  /**
   * Returns the configured HTTP MCP servers.
   *
   * @return the server list; never {@code null}, empty when none configured
   */
  public List<Server> getServers() {
    return servers;
  }

  /**
   * Sets the configured HTTP MCP servers.
   *
   * @param servers the server list
   */
  public void setServers(final List<Server> servers) {
    this.servers = servers == null ? new ArrayList<>() : servers;
  }

  /**
   * Returns how often each HTTP MCP connection is health-checked (and rebuilt if broken).
   *
   * @return the interval in seconds; {@code 0} or less disables the check
   */
  public int getHealthCheckIntervalSeconds() {
    return healthCheckIntervalSeconds;
  }

  /**
   * Sets how often each HTTP MCP connection is health-checked.
   *
   * @param healthCheckIntervalSeconds the interval in seconds; {@code 0} or less disables it
   */
  public void setHealthCheckIntervalSeconds(final int healthCheckIntervalSeconds) {
    this.healthCheckIntervalSeconds = healthCheckIntervalSeconds;
  }

  /** Definition of a single external HTTP MCP server. */
  @SuppressWarnings("PMD.DataClass")
  public static class Server {

    /** Creates a server definition with default values; Spring populates it from properties. */
    public Server() {}

    private String name = "http-mcp-server";
    private String url = "";
    private boolean enabled = true;
    private @Nullable Integer timeoutSeconds;
    private @Nullable String protocolVersion;
    private String keywordMatch = "any";
    private List<String> headers = new ArrayList<>();

    /**
     * Returns the display name used in logs and tool routing.
     *
     * @return the server name
     */
    public String getName() {
      return name;
    }

    /**
     * Sets the display name.
     *
     * @param name the server name
     */
    public void setName(final String name) {
      this.name = name;
    }

    /**
     * Returns the base URL; {@code /mcp} is appended automatically if absent.
     *
     * @return the base URL
     */
    public String getUrl() {
      return url;
    }

    /**
     * Sets the base URL.
     *
     * @param url the base URL
     */
    public void setUrl(final String url) {
      this.url = url;
    }

    /**
     * Returns whether this server should be connected on startup.
     *
     * @return {@code true} if enabled
     */
    public boolean isEnabled() {
      return enabled;
    }

    /**
     * Sets whether this server should be connected on startup.
     *
     * @param enabled {@code true} to enable
     */
    public void setEnabled(final boolean enabled) {
      this.enabled = enabled;
    }

    /**
     * Returns the per-tool-call timeout in seconds, or {@code null} to inherit {@code
     * mcp.external.tool-timeout-seconds}.
     *
     * @return the timeout in seconds, or {@code null}
     */
    public @Nullable Integer getTimeoutSeconds() {
      return timeoutSeconds;
    }

    /**
     * Sets the per-tool-call timeout in seconds.
     *
     * @param timeoutSeconds the timeout in seconds, or {@code null} to inherit the global default
     */
    public void setTimeoutSeconds(final @Nullable Integer timeoutSeconds) {
      this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Returns the MCP protocol version to use, or {@code null} to let langchain4j auto-detect it.
     *
     * @return the protocol version (e.g. {@code "2025-11-25"}), or {@code null}
     */
    public @Nullable String getProtocolVersion() {
      return protocolVersion;
    }

    /**
     * Pins the MCP protocol version, skipping langchain4j's detection probe on every connect.
     *
     * @param protocolVersion the protocol version, or {@code null}/blank to auto-detect
     */
    public void setProtocolVersion(final @Nullable String protocolVersion) {
      this.protocolVersion = protocolVersion;
    }

    /**
     * Returns how prompts match this server's tools by keyword: {@code any} (the default) or {@code
     * all}. See {@link McpClientSupport#predicateFromName(String, boolean)}.
     *
     * @return {@code "any"} or {@code "all"}
     */
    public String getKeywordMatch() {
      return keywordMatch;
    }

    /**
     * Sets how prompts match this server's tools by keyword. {@code all} requires every significant
     * word of a tool's name (for servers whose tool names are built from common words, such as
     * {@code create_app} or {@code review_file}); anything else keeps the default.
     *
     * @param keywordMatch {@code "any"} or {@code "all"}
     */
    public void setKeywordMatch(final String keywordMatch) {
      this.keywordMatch = keywordMatch;
    }

    /**
     * Returns {@code true} when {@link #getKeywordMatch()} is {@code all} (case-insensitive).
     *
     * @return whether every keyword must match
     */
    public boolean matchesAllKeywords() {
      return "all".equalsIgnoreCase(keywordMatch == null ? "" : keywordMatch.trim());
    }

    /**
     * Returns the extra HTTP headers ({@code "Name: Value"} form) sent on every request.
     *
     * @return the header list; never {@code null}
     */
    public List<String> getHeaders() {
      return headers;
    }

    /**
     * Sets the extra HTTP headers ({@code "Name: Value"} form) sent on every request.
     *
     * @param headers the header list
     */
    public void setHeaders(final List<String> headers) {
      this.headers = headers == null ? new ArrayList<>() : headers;
    }
  }
}
