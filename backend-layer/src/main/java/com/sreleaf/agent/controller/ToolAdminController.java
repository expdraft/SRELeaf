package com.sreleaf.agent.controller;

import com.sreleaf.agent.common.Result;
import com.sreleaf.agent.dto.ToolsStatusResponse;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.tools.McpToolManager;
import com.sreleaf.agent.tools.OpsTelemetryTool;
import com.sreleaf.agent.tools.OpsTicketTool;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.springframework.aop.support.AopUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@RestController
@RequestMapping("/api/v1/tools")
public class ToolAdminController {

    private final List<Object> localToolBeans;
    private final McpToolManager mcpToolManager;

    public ToolAdminController(OpsTicketTool opsTicketTool,
                               OpsTelemetryTool opsTelemetryTool,
                               McpToolManager mcpToolManager) {
        this.localToolBeans = List.of(opsTicketTool, opsTelemetryTool);
        this.mcpToolManager = mcpToolManager;
    }

    @GetMapping
    public Result<ToolsStatusResponse> listTools() {
        UserContext.requireUserId();
        List<ToolsStatusResponse.LocalToolInfo> localTools = discoverLocalTools();
        McpToolManager.McpStatusSnapshot mcpStatus = mcpToolManager.inspectStatus();
        return Result.ok(new ToolsStatusResponse(localTools, mcpStatus));
    }

    private List<ToolsStatusResponse.LocalToolInfo> discoverLocalTools() {
        List<ToolsStatusResponse.LocalToolInfo> result = new ArrayList<>();
        for (Object bean : localToolBeans) {
            Class<?> targetClass = AopUtils.getTargetClass(bean);
            for (Method method : targetClass.getDeclaredMethods()) {
                Tool annotation = method.getAnnotation(Tool.class);
                if (annotation == null) {
                    continue;
                }
                String toolName = (annotation.name() != null && !annotation.name().isBlank())
                        ? annotation.name()
                        : method.getName();
                String description = annotation.value() != null ? String.join(" ", annotation.value()) : "";
                List<String> params = new ArrayList<>();
                for (Parameter param : method.getParameters()) {
                    if (param.isAnnotationPresent(ToolMemoryId.class)) {
                        continue;
                    }
                    params.add(param.getName());
                }
                result.add(new ToolsStatusResponse.LocalToolInfo(
                        toolName,
                        targetClass.getSimpleName(),
                        description,
                        params
                ));
            }
        }
        result.sort(Comparator.comparing(ToolsStatusResponse.LocalToolInfo::beanName)
                .thenComparing(ToolsStatusResponse.LocalToolInfo::name));
        return result;
    }
}
