package com.sreleaf.agent.dto;

public record MetricsSummaryResponse(
        long totalRequests,
        long successRequests,
        long errorRequests,
        long rateLimitedRequests,
        long totalPromptTokens,
        long totalCompletionTokens,
        long totalTokens,
        double avgTtftMs,
        double avgLatencyMs,
        long l1CacheHits,
        long l2CacheHits,
        double cacheHitRate,
        long degradedCount
) {
}
