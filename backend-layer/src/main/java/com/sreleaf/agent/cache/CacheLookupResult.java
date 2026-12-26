package com.sreleaf.agent.cache;

public record CacheLookupResult(
        boolean hit,
        CacheHitType hitType,
        String response,
        Double similarity
) {
    public static CacheLookupResult miss() {
        return new CacheLookupResult(false, CacheHitType.NONE, null, null);
    }

    public static CacheLookupResult l1Hit(String response) {
        return new CacheLookupResult(true, CacheHitType.L1_EXACT, response, 1.0);
    }

    public static CacheLookupResult l2Hit(String response, double similarity) {
        return new CacheLookupResult(true, CacheHitType.L2_SEMANTIC, response, similarity);
    }
}
