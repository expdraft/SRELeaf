package com.sreleaf.agent.tools;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sreleaf.agent.entity.KbDocument;
import com.sreleaf.agent.entity.LlmAuditLog;
import com.sreleaf.agent.mapper.KbDocumentMapper;
import com.sreleaf.agent.mapper.LlmAuditLogMapper;
import com.sreleaf.agent.security.MemoryIdUtil;
import com.sreleaf.agent.security.UserContext;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

@Component
public class OpsTelemetryTool {

    private static final int DEFAULT_RECENT_HOURS = 24;
    private static final int MIN_RECENT_HOURS = 1;
    private static final int MAX_RECENT_HOURS = 168;
    private static final int MAX_FAILURE_SAMPLES = 5;
    private static final int MAX_DOCS_LIMIT = 20;
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final LlmAuditLogMapper llmAuditLogMapper;
    private final KbDocumentMapper kbDocumentMapper;
    private final ToolAuditSupport auditSupport;

    public OpsTelemetryTool(LlmAuditLogMapper llmAuditLogMapper,
                            KbDocumentMapper kbDocumentMapper,
                            ToolAuditSupport auditSupport) {
        this.llmAuditLogMapper = llmAuditLogMapper;
        this.kbDocumentMapper = kbDocumentMapper;
        this.auditSupport = auditSupport;
    }

    @Tool("只读查询当前登录用户在最近 N 小时内的模型调用统计与失败摘要（调用量、平均延迟、缓存命中率、降级次数与最近失败记录）。")
    public String getMyUsageAndErrors(
            @P(value = "查询最近多少小时，范围 1 到 168，默认 24", required = false) Integer recentHours,
            @ToolMemoryId Object memoryId) {

        String argsDesc = "recentHours=" + recentHours;
        return auditSupport.execute("getMyUsageAndErrors", memoryId, argsDesc, () -> {
            Long userId = resolveUserId(memoryId);
            if (userId == null) {
                return ToolAuditSupport.Outcome.rejected("无法识别当前登录用户身份，无法查询个人调用统计。");
            }
            int hours = recentHours == null ? DEFAULT_RECENT_HOURS : recentHours;
            if (hours < MIN_RECENT_HOURS || hours > MAX_RECENT_HOURS) {
                return ToolAuditSupport.Outcome.rejected(
                        "参数校验失败：recentHours 必须在 " + MIN_RECENT_HOURS + " 到 " + MAX_RECENT_HOURS + " 小时之间。");
            }

            LocalDateTime since = LocalDateTime.now().minusHours(hours);
            Map<String, Object> row = llmAuditLogMapper.selectUserRecentSummary(userId, since);
            long total = getLong(row, "totalRequests");
            long success = getLong(row, "successRequests");
            long errors = getLong(row, "errorRequests");
            long rateLimited = getLong(row, "rateLimitedRequests");
            long totalTokens = getLong(row, "totalTokens");
            double avgTtft = round2(getDouble(row, "avgTtftMs"));
            double avgLatency = round2(getDouble(row, "avgLatencyMs"));
            long cacheHits = getLong(row, "cacheHits");
            long degraded = getLong(row, "degradedCount");
            double hitRatePct = total == 0L ? 0.0 : round2((cacheHits * 100.0) / total);

            StringBuilder sb = new StringBuilder();
            sb.append("当前用户最近 ").append(hours).append(" 小时调用统计：\n")
                    .append("- 总请求数：").append(total)
                    .append("（成功 ").append(success)
                    .append(" / 失败 ").append(errors)
                    .append(" / 限流 ").append(rateLimited).append("）\n")
                    .append("- Token 总消耗：").append(totalTokens).append("\n")
                    .append("- 平均 TTFT：").append(avgTtft).append(" ms | 平均总耗时：").append(avgLatency).append(" ms\n")
                    .append("- 缓存命中：").append(cacheHits).append(" 次（命中率 ").append(hitRatePct).append("%）\n")
                    .append("- 降级次数：").append(degraded);

            List<LlmAuditLog> failures = llmAuditLogMapper.selectRecentFailures(userId, since, MAX_FAILURE_SAMPLES);
            if (failures != null && !failures.isEmpty()) {
                sb.append("\n最近失败/限流记录（最多 ").append(MAX_FAILURE_SAMPLES).append(" 条）：\n");
                for (LlmAuditLog f : failures) {
                    sb.append("- [").append(formatTs(f.getCreatedAt())).append("] ")
                            .append(f.getStatus())
                            .append(" | traceId=").append(f.getTraceId())
                            .append(" | model=").append(f.getModelName())
                            .append(" | 原因=").append(auditSupport.sanitize(f.getErrorMsg(), 100))
                            .append("\n");
                }
            } else {
                sb.append("\n- 最近 ").append(hours).append(" 小时内无失败或限流记录。");
            }
            return ToolAuditSupport.Outcome.success(sb.toString().trim());
        });
    }

    @Tool("列出当前登录用户已解析就绪（READY）的知识库文档清单及其切片数量。")
    public String listMyKnowledgeDocs(@ToolMemoryId Object memoryId) {
        return auditSupport.execute("listMyKnowledgeDocs", memoryId, "status=READY", () -> {
            Long userId = resolveUserId(memoryId);
            if (userId == null) {
                return ToolAuditSupport.Outcome.rejected("无法识别当前登录用户身份，无法查询知识库文档清单。");
            }
            List<KbDocument> docs = kbDocumentMapper.selectList(new LambdaQueryWrapper<KbDocument>()
                    .eq(KbDocument::getUserId, userId)
                    .eq(KbDocument::getStatus, KbDocument.STATUS_READY)
                    .orderByDesc(KbDocument::getCreatedAt)
                    .orderByDesc(KbDocument::getId)
                    .last("LIMIT " + MAX_DOCS_LIMIT));

            if (docs == null || docs.isEmpty()) {
                return ToolAuditSupport.Outcome.success("当前用户暂无已就绪（READY）的知识库文档。");
            }

            StringBuilder sb = new StringBuilder();
            sb.append("当前用户已就绪（READY）的知识库文档共 ").append(docs.size()).append(" 篇：\n");
            for (KbDocument doc : docs) {
                sb.append("- [DocId=").append(doc.getId()).append("] ")
                        .append(doc.getFileName())
                        .append(" | 切片数=").append(doc.getChunkCount() != null ? doc.getChunkCount() : 0)
                        .append(" | 大小=").append(formatSize(doc.getFileSize()))
                        .append(" | 入库时间=").append(formatTs(doc.getUpdatedAt() != null ? doc.getUpdatedAt() : doc.getCreatedAt()))
                        .append("\n");
            }
            return ToolAuditSupport.Outcome.success(sb.toString().trim());
        });
    }

    private Long resolveUserId(Object memoryId) {
        String extracted = MemoryIdUtil.extractUserId(memoryId);
        if (extracted != null) {
            try {
                return Long.parseLong(extracted);
            } catch (NumberFormatException ignored) {
                // fallback to ThreadLocal context
            }
        }
        return UserContext.getUserId();
    }

    private long getLong(Map<String, Object> row, String key) {
        Object val = lookupCaseInsensitive(row, key);
        return val instanceof Number number ? number.longValue() : 0L;
    }

    private double getDouble(Map<String, Object> row, String key) {
        Object val = lookupCaseInsensitive(row, key);
        return val instanceof Number number ? number.doubleValue() : 0.0;
    }

    private Object lookupCaseInsensitive(Map<String, Object> row, String key) {
        if (row == null) {
            return null;
        }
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

    private String formatTs(LocalDateTime time) {
        return time == null ? "-" : time.format(TS_FMT);
    }

    private String formatSize(Long bytes) {
        if (bytes == null) {
            return "-";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
    }
}
