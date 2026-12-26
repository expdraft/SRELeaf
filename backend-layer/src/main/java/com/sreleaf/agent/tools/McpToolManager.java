package com.sreleaf.agent.tools;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.service.tool.ToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.util.List;

public class McpToolManager implements DisposableBean {

    public static final String STATUS_DISABLED = "DISABLED";
    public static final String STATUS_CONNECTED = "CONNECTED";
    public static final String STATUS_DISCONNECTED = "DISCONNECTED";

    private static final Logger logger = LoggerFactory.getLogger(McpToolManager.class);

    private final boolean enabled;
    private final String serverUrl;
    private final McpClient mcpClient;
    private final ToolProvider toolProvider;
    private volatile String lastError;

    public McpToolManager(boolean enabled,
                          String serverUrl,
                          McpClient mcpClient,
                          ToolProvider toolProvider,
                          String lastError) {
        this.enabled = enabled;
        this.serverUrl = serverUrl;
        this.mcpClient = mcpClient;
        this.toolProvider = toolProvider;
        this.lastError = lastError;
    }

    public record McpStatusSnapshot(
            boolean enabled,
            String serverUrl,
            String status,
            List<McpToolItem> tools,
            String error
    ) {
    }

    public record McpToolItem(String name, String description) {
    }

    public boolean isEnabled() {
        return enabled;
    }

    public ToolProvider getToolProvider() {
        return toolProvider;
    }

    public McpStatusSnapshot inspectStatus() {
        if (!enabled) {
            return new McpStatusSnapshot(false, serverUrl, STATUS_DISABLED, List.of(), null);
        }
        if (mcpClient == null) {
            return new McpStatusSnapshot(true, serverUrl, STATUS_DISCONNECTED, List.of(), lastError);
        }
        try {
            mcpClient.checkHealth();
            List<ToolSpecification> specs = mcpClient.listTools();
            List<McpToolItem> items = specs == null ? List.of() : specs.stream()
                    .map(s -> new McpToolItem(s.name(), s.description() != null ? s.description() : ""))
                    .toList();
            lastError = null;
            return new McpStatusSnapshot(true, serverUrl, STATUS_CONNECTED, items, null);
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            lastError = msg;
            logger.warn("MCP health check failed for {}: {}", serverUrl, msg);
            return new McpStatusSnapshot(true, serverUrl, STATUS_DISCONNECTED, List.of(), msg);
        }
    }

    @Override
    public void destroy() {
        if (mcpClient != null) {
            try {
                mcpClient.close();
                logger.info("Closed MCP client connection cleanly for {}", serverUrl);
            } catch (Exception ex) {
                logger.warn("Error closing MCP client: {}", ex.getMessage());
            }
        }
    }
}
