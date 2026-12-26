package com.sreleaf.agent.ratelimit;

public record RateLimitDecision(
        boolean allowed,
        String dimension,
        long retryAfterMs,
        long currentRpm,
        long currentTpm
) {
    public static RateLimitDecision allow(long currentRpm, long currentTpm) {
        return new RateLimitDecision(true, "OK", 0L, currentRpm, currentTpm);
    }

    public static RateLimitDecision failOpen() {
        return new RateLimitDecision(true, "FAIL_OPEN", 0L, 0L, 0L);
    }

    public static RateLimitDecision reject(String dimension, long retryAfterMs, long currentRpm, long currentTpm) {
        return new RateLimitDecision(false, dimension, Math.max(1L, retryAfterMs), currentRpm, currentTpm);
    }
}
