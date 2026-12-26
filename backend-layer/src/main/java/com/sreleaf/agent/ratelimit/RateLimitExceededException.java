package com.sreleaf.agent.ratelimit;

public class RateLimitExceededException extends RuntimeException {

    private final String dimension;
    private final long retryAfterMs;
    private final long currentRpm;
    private final long currentTpm;

    public RateLimitExceededException(String dimension, long retryAfterMs, long currentRpm, long currentTpm) {
        super(buildMessage(dimension, retryAfterMs));
        this.dimension = dimension;
        this.retryAfterMs = Math.max(1L, retryAfterMs);
        this.currentRpm = currentRpm;
        this.currentTpm = currentTpm;
    }

    public String getDimension() {
        return dimension;
    }

    public long getRetryAfterMs() {
        return retryAfterMs;
    }

    public long getRetryAfterSeconds() {
        return Math.max(1L, (retryAfterMs + 999L) / 1000L);
    }

    public long getCurrentRpm() {
        return currentRpm;
    }

    public long getCurrentTpm() {
        return currentTpm;
    }

    private static String buildMessage(String dimension, long retryAfterMs) {
        long retrySeconds = Math.max(1L, (Math.max(1L, retryAfterMs) + 999L) / 1000L);
        if ("TPM".equalsIgnoreCase(dimension)) {
            return "Token 消耗超出窗口配额（触发 TPM 限流），请在 " + retrySeconds + " 秒后重试";
        }
        return "请求过于频繁（触发 RPM 限流），请在 " + retrySeconds + " 秒后重试";
    }
}
