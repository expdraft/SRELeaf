package com.sreleaf.agent.dto;

import com.sreleaf.agent.tools.McpToolManager;

import java.util.List;

public record ToolsStatusResponse(
        List<LocalToolInfo> localTools,
        McpToolManager.McpStatusSnapshot mcp
) {
    public record LocalToolInfo(
            String name,
            String beanName,
            String description,
            List<String> parameters
    ) {
    }
}
