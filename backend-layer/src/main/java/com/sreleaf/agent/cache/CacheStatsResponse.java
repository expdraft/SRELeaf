package com.sreleaf.agent.cache;

public record CacheStatsResponse(
        long l1Hits,
        long l2Hits,
        long totalHits,
        long misses,
        long totalLookups,
        double hitRate,
        boolean semanticEnabled,
        double similarityThreshold,
        long ttlSeconds,
        long currentUserL2Entries
) {
}
