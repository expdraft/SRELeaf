package com.sreleaf.agent.services;

import com.sreleaf.agent.cache.CacheHitType;
import com.sreleaf.agent.dto.MetricsSummaryResponse;
import com.sreleaf.agent.entity.LlmAuditLog;
import com.sreleaf.agent.mapper.LlmAuditLogMapper;
import com.sreleaf.agent.observability.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class AuditLogService {

    private static final Logger logger = LoggerFactory.getLogger(AuditLogService.class);
    private static final int MAX_ERROR_MSG_LEN = 980;

    private final LlmAuditLogMapper llmAuditLogMapper;

    public AuditLogService(LlmAuditLogMapper llmAuditLogMapper) {
        this.llmAuditLogMapper = llmAuditLogMapper;
    }

    @Async("auditExecutor")
    public void recordAsync(LlmAuditLog auditLog) {
        if (auditLog == null) {
            return;
        }
        String traceId = auditLog.getTraceId();
        if (traceId == null || traceId.isBlank()) {
            traceId = TraceContext.generateTraceId();
            auditLog.setTraceId(traceId);
        }
        if (auditLog.getCacheHitType() == null || auditLog.getCacheHitType().isBlank()) {
            auditLog.setCacheHitType(CacheHitType.NONE.name());
        }
        if (auditLog.getDegraded() == null) {
            auditLog.setDegraded(0);
        }
        if (auditLog.getPromptTokens() == null) {
            auditLog.setPromptTokens(0);
        }
        if (auditLog.getCompletionTokens() == null) {
            auditLog.setCompletionTokens(0);
        }
        if (auditLog.getTotalTokens() == null) {
            auditLog.setTotalTokens(auditLog.getPromptTokens() + auditLog.getCompletionTokens());
        }
        if (auditLog.getErrorMsg() != null && auditLog.getErrorMsg().length() > MAX_ERROR_MSG_LEN) {
            auditLog.setErrorMsg(auditLog.getErrorMsg().substring(0, MAX_ERROR_MSG_LEN) + "...");
        }

        final String logTraceId = traceId;
        TraceContext.runWithTrace(logTraceId, () -> {
            try {
                llmAuditLogMapper.insert(auditLog);
            } catch (Exception ex) {
                logger.warn("Failed to persist llm_audit_log asynchronously (traceId={}, userId={}): {}",
                        logTraceId, auditLog.getUserId(), ex.getMessage());
            }
        });
    }

    public MetricsSummaryResponse getUserSummary(Long userId) {
        Map<String, Object> row = llmAuditLogMapper.selectUserSummary(userId);
        if (row == null || row.isEmpty()) {
            return new MetricsSummaryResponse(0, 0, 0, 0, 0, 0, 0, 0.0, 0.0, 0, 0, 0.0, 0);
        }
        long totalRequests = getLong(row, "totalRequests");
        long successRequests = getLong(row, "successRequests");
        long errorRequests = getLong(row, "errorRequests");
        long rateLimitedRequests = getLong(row, "rateLimitedRequests");
        long totalPromptTokens = getLong(row, "totalPromptTokens");
        long totalCompletionTokens = getLong(row, "totalCompletionTokens");
        long totalTokens = getLong(row, "totalTokens");
        double avgTtftMs = round2(getDouble(row, "avgTtftMs"));
        double avgLatencyMs = round2(getDouble(row, "avgLatencyMs"));
        long l1Hits = getLong(row, "l1Hits");
        long l2Hits = getLong(row, "l2Hits");
        long degradedCount = getLong(row, "degradedCount");

        double cacheHitRate = totalRequests == 0L
                ? 0.0
                : Math.round(((l1Hits + l2Hits) * 10000.0) / totalRequests) / 10000.0;

        return new MetricsSummaryResponse(
                totalRequests,
                successRequests,
                errorRequests,
                rateLimitedRequests,
                totalPromptTokens,
                totalCompletionTokens,
                totalTokens,
                avgTtftMs,
                avgLatencyMs,
                l1Hits,
                l2Hits,
                cacheHitRate,
                degradedCount
        );
    }

    private long getLong(Map<String, Object> row, String key) {
        Object val = lookupCaseInsensitive(row, key);
        if (val instanceof Number number) {
            return number.longValue();
        }
        return 0L;
    }

    private double getDouble(Map<String, Object> row, String key) {
        Object val = lookupCaseInsensitive(row, key);
        if (val instanceof Number number) {
            return number.doubleValue();
        }
        return 0.0;
    }

    private Object lookupCaseInsensitive(Map<String, Object> row, String key) {
        if (row.containsKey(key)) {
            return row.get(key);
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private double round2(double val) {
        return Math.round(val * 100.0) / 100.0;
    }
}
