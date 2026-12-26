package com.sreleaf.agent.controller;

import com.sreleaf.agent.common.Result;
import com.sreleaf.agent.dto.MetricsSummaryResponse;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.services.AuditLogService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/metrics")
public class MetricsSummaryController {

    private final AuditLogService auditLogService;

    public MetricsSummaryController(AuditLogService auditLogService) {
        this.auditLogService = auditLogService;
    }

    @GetMapping("/summary")
    public Result<MetricsSummaryResponse> summary() {
        Long userId = UserContext.requireUserId();
        return Result.ok(auditLogService.getUserSummary(userId));
    }
}
