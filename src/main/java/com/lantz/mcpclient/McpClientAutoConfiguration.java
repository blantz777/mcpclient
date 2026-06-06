package com.lantz.mcpclient;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Spring Boot auto-configuration for the MCP client library.
 *
 * <p>Registers {@link ExternalMcpRegistry} as a Spring bean when no other bean of
 * that type is present in the application context. This allows consuming applications
 * to provide their own subclass or alternative implementation by simply declaring a
 * bean of type {@link ExternalMcpRegistry} — the auto-configured default will be
 * skipped.</p>
 *
 * <p>The registry scans {@code classpath:/mcp/*.jar} on startup and launches each
 * JAR as a stdio MCP subprocess. No additional configuration is required beyond
 * placing MCP server JARs under {@code src/main/resources/mcp/}.</p>
 *
 * <p>Optional application properties:</p>
 * <ul>
 *   <li>{@code mcp.external.tool-timeout-seconds} (default: 90)</li>
 *   <li>{@code mcp.server.version} (default: 1.0.0)</li>
 * </ul>
 */
@AutoConfiguration
public class McpClientAutoConfiguration {

    /** Creates the auto-configuration entry point. */
    public McpClientAutoConfiguration() {}

    /**
     * Registers the {@link ExternalMcpRegistry} bean.
     *
     * <p>Skipped if the application context already contains an {@link ExternalMcpRegistry}
     * bean, allowing consuming applications to override with a custom implementation.</p>
     *
     * @return a new {@link ExternalMcpRegistry} instance
     */
    @Bean
    @ConditionalOnMissingBean
    public ExternalMcpRegistry externalMcpRegistry() {
        return new ExternalMcpRegistry();
    }
}
