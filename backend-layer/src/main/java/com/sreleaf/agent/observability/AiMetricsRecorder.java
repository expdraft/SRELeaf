package com.sreleaf.agent.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

@Component
public class AiMetricsRecorder {

    public static final String METRIC_LLM_REQUESTS = "sreleaf_llm_requests_total";
    public static final String METRIC_LLM_TTFT = "sreleaf_llm_ttft_seconds";
    public static final String METRIC_LLM_LATENCY = "sreleaf_llm_latency_seconds";
    public static final String METRIC_LLM_TOKENS = "sreleaf_llm_tokens_total";
    public static final String METRIC_RAG_RETRIEVAL = "sreleaf_rag_retrieval_seconds";
    public static final String METRIC_RATELIMIT_REJECTED = "sreleaf_ratelimit_rejected_total";
    public static final String METRIC_KB_INGESTION = "sreleaf_kb_ingestion_seconds";
    public static final String METRIC_TOOL_CALLS = "sreleaf_tool_calls_total";
    public static final String METRIC_WORKFLOW_NODE = "sreleaf_workflow_node_seconds";

    private final MeterRegistry meterRegistry;

    public AiMetricsRecorder(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void recordLlmRequest(String model, String status, String cacheHit, boolean degraded) {
        Counter.builder(METRIC_LLM_REQUESTS)
                .description("Total LLM chat requests handled by SRELeaf")
                .tag("model", safeTag(model, "unknown"))
                .tag("status", safeTag(status, "UNKNOWN"))
                .tag("cache_hit", safeTag(cacheHit, "NONE"))
                .tag("degraded", String.valueOf(degraded))
                .register(meterRegistry)
                .increment();
    }

    public void recordTtft(String model, long ttftMs) {
        if (ttftMs < 0) {
            return;
        }
        Timer.builder(METRIC_LLM_TTFT)
                .description("Time to first token for streaming LLM responses")
                .tag("model", safeTag(model, "unknown"))
                .register(meterRegistry)
                .record(ttftMs, TimeUnit.MILLISECONDS);
    }

    public void recordLatency(String model, String cacheHit, long latencyMs) {
        if (latencyMs < 0) {
            return;
        }
        Timer.builder(METRIC_LLM_LATENCY)
                .description("End-to-end latency for SRELeaf chat requests")
                .tag("model", safeTag(model, "unknown"))
                .tag("cache_hit", safeTag(cacheHit, "NONE"))
                .register(meterRegistry)
                .record(latencyMs, TimeUnit.MILLISECONDS);
    }

    public void recordTokens(String model, long promptTokens, long completionTokens) {
        String safeModel = safeTag(model, "unknown");
        if (promptTokens > 0) {
            Counter.builder(METRIC_LLM_TOKENS)
                    .description("Total LLM tokens consumed by type and model")
                    .tag("type", "prompt")
                    .tag("model", safeModel)
                    .register(meterRegistry)
                    .increment(promptTokens);
        }
        if (completionTokens > 0) {
            Counter.builder(METRIC_LLM_TOKENS)
                    .description("Total LLM tokens consumed by type and model")
                    .tag("type", "completion")
                    .tag("model", safeModel)
                    .register(meterRegistry)
                    .increment(completionTokens);
        }
    }

    public void recordRagRetrieval(long elapsedNanos) {
        if (elapsedNanos < 0) {
            return;
        }
        Timer.builder(METRIC_RAG_RETRIEVAL)
                .description("RAG retrieval and reranking duration")
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordRateLimitRejected(String dimension) {
        String normalized = safeTag(dimension, "rpm").toLowerCase(Locale.ROOT);
        Counter.builder(METRIC_RATELIMIT_REJECTED)
                .description("Total requests rejected by sliding-window rate limiter")
                .tag("dimension", normalized)
                .register(meterRegistry)
                .increment();
    }

    public void recordKbIngestion(String fileType, String status, long elapsedNanos) {
        if (elapsedNanos < 0) {
            return;
        }
        Timer.builder(METRIC_KB_INGESTION)
                .description("Async knowledge base document parsing and ingestion duration")
                .tag("file_type", safeTag(fileType, "unknown").toLowerCase(Locale.ROOT))
                .tag("status", safeTag(status, "UNKNOWN").toUpperCase(Locale.ROOT))
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordToolCall(String tool, String status) {
        Counter.builder(METRIC_TOOL_CALLS)
                .description("Total local and MCP tool invocations")
                .tag("tool", safeTag(tool, "unknown"))
                .tag("status", safeTag(status, "UNKNOWN").toUpperCase(Locale.ROOT))
                .register(meterRegistry)
                .increment();
    }

    public void recordWorkflowNode(String node, long elapsedNanos) {
        if (elapsedNanos < 0) {
            return;
        }
        Timer.builder(METRIC_WORKFLOW_NODE)
                .description("Execution latency of each LangGraph4j workflow node")
                .tag("node", safeTag(node, "unknown"))
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    private String safeTag(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }
}
