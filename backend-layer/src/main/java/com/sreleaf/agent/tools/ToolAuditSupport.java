package com.sreleaf.agent.tools;

import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.observability.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Component
public class ToolAuditSupport {

    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_ERROR = "ERROR";

    private static final Logger logger = LoggerFactory.getLogger(ToolAuditSupport.class);
    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(sk-[a-zA-Z0-9_-]{8,}|bearer\\s+[a-zA-Z0-9._-]{8,}|password\\s*[=:]\\s*\\S+|token\\s*[=:]\\s*\\S+)"
    );

    private final AiMetricsRecorder metricsRecorder;

    public ToolAuditSupport(AiMetricsRecorder metricsRecorder) {
        this.metricsRecorder = metricsRecorder;
    }

    public record Outcome(String status, String payload) {
        public static Outcome success(String payload) {
            return new Outcome(STATUS_SUCCESS, payload);
        }

        public static Outcome rejected(String payload) {
            return new Outcome(STATUS_REJECTED, payload);
        }
    }

    public String execute(String toolName, Object memoryId, String argsSummary, Supplier<Outcome> action) {
        String traceId = TraceContext.resolveTraceId(memoryId);
        AtomicReference<String> resultHolder = new AtomicReference<>("");

        TraceContext.runWithTrace(traceId, () -> {
            long startNanos = System.nanoTime();
            String safeArgs = sanitize(argsSummary, 160);
            try {
                Outcome outcome = action.get();
                String status = outcome != null && outcome.status() != null ? outcome.status() : STATUS_SUCCESS;
                String payload = outcome != null && outcome.payload() != null ? outcome.payload() : "";
                long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                metricsRecorder.recordToolCall(toolName, status);
                logger.info("Tool call finished: tool={}, status={}, elapsedMs={}, args={}",
                        toolName, status, elapsedMs, safeArgs);
                resultHolder.set(payload);
            } catch (Exception ex) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                metricsRecorder.recordToolCall(toolName, STATUS_ERROR);
                logger.error("Tool call failed: tool={}, status=ERROR, elapsedMs={}, args={}, error={}",
                        toolName, elapsedMs, safeArgs, ex.getMessage(), ex);
                resultHolder.set("工具执行失败：" + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
            }
        });

        return resultHolder.get();
    }

    public String sanitize(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String singleLine = raw.replaceAll("[\\r\\n]+", " ").trim();
        String masked = SECRET_PATTERN.matcher(singleLine).replaceAll("***");
        return masked.length() > maxLen ? masked.substring(0, maxLen) + "..." : masked;
    }
}
