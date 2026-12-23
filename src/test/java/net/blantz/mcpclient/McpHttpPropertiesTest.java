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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class McpHttpPropertiesTest {

  @Test
  void binder_bindsIndexedServerListWithRelaxedNamesAndNestedHeaders() {
    Map<String, Object> p = new HashMap<>();
    p.put("mcp.http.servers[0].name", "github");
    p.put("mcp.http.servers[0].url", "https://api.githubcopilot.com");
    p.put("mcp.http.servers[0].headers[0]", "Authorization: Bearer ghp_x");
    p.put("mcp.http.servers[1].name", "sample");
    p.put("mcp.http.servers[1].url", "http://localhost:8090");
    p.put("mcp.http.servers[1].enabled", "false");
    p.put("mcp.http.servers[1].timeout-seconds", "30"); // relaxed kebab → timeoutSeconds
    p.put("mcp.http.servers[1].headers[0]", "X-API-Key: secret");

    McpHttpProperties bound =
        new Binder(new MapConfigurationPropertySource(p))
            .bind("mcp.http", McpHttpProperties.class)
            .get();

    assertAll(
        () -> assertThat(bound.getServers()).hasSize(2),
        () -> assertThat(bound.getServers().get(0).getName()).isEqualTo("github"),
        () -> assertThat(bound.getServers().get(0).isEnabled()).isTrue(), // default
        () -> assertThat(bound.getServers().get(0).getTimeoutSeconds()).isNull(),
        () ->
            assertThat(bound.getServers().get(0).getHeaders())
                .containsExactly("Authorization: Bearer ghp_x"),
        () -> assertThat(bound.getServers().get(1).isEnabled()).isFalse(),
        () -> assertThat(bound.getServers().get(1).getTimeoutSeconds()).isEqualTo(30),
        () ->
            assertThat(bound.getServers().get(1).getHeaders())
                .containsExactly("X-API-Key: secret"));
  }

  @Test
  void defaults_emptyServerList() {
    assertThat(new McpHttpProperties().getServers()).isEmpty();
  }

  @Test
  void setServers_nullCoercedToEmpty() {
    McpHttpProperties props = new McpHttpProperties();
    props.setServers(null);
    assertThat(props.getServers()).isEmpty();
  }

  @Test
  void setServers_storesList() {
    McpHttpProperties props = new McpHttpProperties();
    McpHttpProperties.Server s = new McpHttpProperties.Server();
    props.setServers(List.of(s));
    assertThat(props.getServers()).containsExactly(s);
  }

  @Test
  void server_defaults() {
    McpHttpProperties.Server s = new McpHttpProperties.Server();
    assertAll(
        () -> assertThat(s.getName()).isEqualTo("http-mcp-server"),
        () -> assertThat(s.getUrl()).isEmpty(),
        () -> assertThat(s.isEnabled()).isTrue(),
        () -> assertThat(s.getTimeoutSeconds()).isNull(),
        () -> assertThat(s.getHeaders()).isEmpty());
  }

  @Test
  void server_settersAndGetters() {
    McpHttpProperties.Server s = new McpHttpProperties.Server();
    s.setName("github");
    s.setUrl("https://api.githubcopilot.com");
    s.setEnabled(false);
    s.setTimeoutSeconds(30);
    s.setHeaders(List.of("Authorization: Bearer t"));
    assertAll(
        () -> assertThat(s.getName()).isEqualTo("github"),
        () -> assertThat(s.getUrl()).isEqualTo("https://api.githubcopilot.com"),
        () -> assertThat(s.isEnabled()).isFalse(),
        () -> assertThat(s.getTimeoutSeconds()).isEqualTo(30),
        () -> assertThat(s.getHeaders()).containsExactly("Authorization: Bearer t"));
  }

  @Test
  void server_keywordMatch() {
    McpHttpProperties.Server s = new McpHttpProperties.Server();
    boolean byDefault = s.matchesAllKeywords();
    String defaultValue = s.getKeywordMatch();
    s.setKeywordMatch(" ALL ");
    boolean all = s.matchesAllKeywords();
    s.setKeywordMatch(null);
    boolean unset = s.matchesAllKeywords();
    s.setKeywordMatch("some");
    assertAll(
        () -> assertThat(defaultValue).isEqualTo("any"),
        () -> assertThat(byDefault).isFalse(),
        () -> assertThat(all).isTrue(),
        () -> assertThat(unset).isFalse(),
        () -> assertThat(s.matchesAllKeywords()).isFalse());
  }

  @Test
  void server_setHeadersNullCoercedToEmpty() {
    McpHttpProperties.Server s = new McpHttpProperties.Server();
    s.setHeaders(null);
    assertThat(s.getHeaders()).isEmpty();
  }
}
