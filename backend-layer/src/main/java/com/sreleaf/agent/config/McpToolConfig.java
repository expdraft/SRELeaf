package com.sreleaf.agent.config;

import com.sreleaf.agent.tools.McpToolManager;
import com.sreleaf.agent.tools.ToolAuditSupport;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.service.tool.ToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;

@Configuration
public class McpToolConfig {

    private static final Logger logger = LoggerFactory.getLogger(McpToolConfig.class);

    @Value("${mcp.enabled:false}")
    private boolean mcpEnabled;

    @Value("${mcp.server.url:http://localhost:8088/mcp}")
    private String mcpServerUrl;

    @Value("${mcp.server.timeout-seconds:15}")
    private long mcpTimeoutSeconds;

    @Bean
    public McpToolManager mcpToolManager(ToolAuditSupport toolAuditSupport) {
        if (!mcpEnabled) {
            logger.info("MCP protocol tools are disabled (mcp.enabled=false).");
            return new McpToolManager(false, mcpServerUrl, null, null, null);
        }
        if (mcpServerUrl == null || mcpServerUrl.isBlank()) {
            logger.warn("MCP is enabled but mcp.server.url is blank; skipping MCP client initialization.");
            return new McpToolManager(true, "", null, null, "mcp.server.url 未配置");
        }

        Duration timeout = Duration.ofSeconds(Math.max(3L, mcpTimeoutSeconds));
        McpClient client = null;
        try {
            McpTransport transport = new StreamableHttpMcpTransport.Builder()
                    .url(mcpServerUrl.trim())
                    .timeout(timeout)
                    .logRequests(false)
                    .logResponses(false)
                    .build();

            client = new DefaultMcpClient.Builder()
                    .key("sreleaf-mcp")
                    .clientName("sreleaf-backend")
                    .clientVersion("1.0.0")
                    .transport(transport)
                    .initializationTimeout(timeout)
                    .toolExecutionTimeout(timeout)
                    .pingTimeout(Duration.ofSeconds(Math.min(5L, Math.max(2L, mcpTimeoutSeconds))))
                    .autoHealthCheck(false)
                    .cacheToolList(true)
                    .build();

            ToolProvider provider = McpToolProvider.builder()
                    .mcpClients(List.of(client))
                    .failIfOneServerFails(false)
                    .toolWrapper(delegate -> (request, memoryId) -> toolAuditSupport.execute(
                            "mcp:" + (request != null ? request.name() : "unknown"),
                            memoryId,
                            request != null ? request.arguments() : "",
                            () -> ToolAuditSupport.Outcome.success(delegate.execute(request, memoryId))
                    ))
                    .build();

            int toolCount = client.listTools() != null ? client.listTools().size() : 0;
            logger.info("Connected to MCP server at {} ({} tools discovered).", mcpServerUrl, toolCount);
            return new McpToolManager(true, mcpServerUrl.trim(), client, provider, null);
        } catch (Exception ex) {
            String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            logger.warn("Failed to connect to MCP server at {} during startup; continuing without MCP tools: {}",
                    mcpServerUrl, reason);
            if (client != null) {
                try {
                    client.close();
                } catch (Exception closeEx) {
                    logger.debug("Ignored error closing failed MCP client: {}", closeEx.getMessage());
                }
            }
            return new McpToolManager(true, mcpServerUrl.trim(), null, null, reason);
        }
    }
}
