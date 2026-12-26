package com.sreleaf.agent.ratelimit;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@Service
public class RateLimitService {

    private static final Logger logger = LoggerFactory.getLogger(RateLimitService.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final DefaultRedisScript<List> slidingWindowScript;
    private final DefaultRedisScript<Long> settleTokensScript;

    public RateLimitService(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;

        this.slidingWindowScript = new DefaultRedisScript<>();
        this.slidingWindowScript.setLocation(new ClassPathResource("lua/rate_limit_sliding_window.lua"));
        this.slidingWindowScript.setResultType(List.class);

        this.settleTokensScript = new DefaultRedisScript<>();
        this.settleTokensScript.setLocation(new ClassPathResource("lua/rate_limit_settle_tokens.lua"));
        this.settleTokensScript.setResultType(Long.class);
    }

    public String resolveRateLimitKey(String keyPrefix, Long userId, HttpServletRequest request) {
        String prefix = (keyPrefix == null || keyPrefix.isBlank()) ? "ops:rl" : keyPrefix.trim();
        if (userId != null) {
            return prefix + ":user:" + userId;
        }
        String clientIp = extractClientIp(request);
        return prefix + ":ip:" + clientIp;
    }

    public long estimateTokens(String text) {
        if (text == null || text.isBlank()) {
            return 1L;
        }
        int asciiChars = 0;
        int nonAsciiChars = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 128) {
                asciiChars++;
            } else {
                nonAsciiChars++;
            }
        }
        long estimated = (long) Math.ceil(asciiChars / 4.0 + nonAsciiChars * 1.5);
        return Math.max(1L, estimated);
    }

    public RateLimitDecision checkAndPreDeduct(String key,
                                               int maxRpm,
                                               long maxTpm,
                                               int windowSeconds,
                                               long estimatedTokens) {
        long nowMs = System.currentTimeMillis();
        long windowMs = Math.max(1L, windowSeconds) * 1000L;
        long preTokens = Math.max(0L, estimatedTokens);
        String requestId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        try {
            List<?> raw = stringRedisTemplate.execute(
                    slidingWindowScript,
                    List.of(key),
                    String.valueOf(nowMs),
                    String.valueOf(windowMs),
                    String.valueOf(maxRpm),
                    String.valueOf(maxTpm),
                    String.valueOf(preTokens),
                    requestId
            );

            if (raw == null || raw.size() < 5) {
                logger.warn("Unexpected empty result from Redis rate limit script for key {}, allowing request (fail-open).", key);
                return RateLimitDecision.failOpen();
            }

            long allowedFlag = asLong(raw.get(0), 1L);
            String dimension = asString(raw.get(1), "OK");
            long retryAfterMs = asLong(raw.get(2), 0L);
            long currentRpm = asLong(raw.get(3), 0L);
            long currentTpm = asLong(raw.get(4), 0L);

            if (allowedFlag == 1L) {
                return RateLimitDecision.allow(currentRpm, currentTpm);
            }
            return RateLimitDecision.reject(dimension, retryAfterMs, currentRpm, currentTpm);
        } catch (Exception ex) {
            logger.warn("Redis rate limit check unavailable for key {} (fail-open): {}", key, ex.getMessage());
            return RateLimitDecision.failOpen();
        }
    }

    public void recordCompletionTokens(String key, int windowSeconds, long completionTokens) {
        if (key == null || key.isBlank() || completionTokens <= 0L) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        long windowMs = Math.max(1L, windowSeconds) * 1000L;
        String requestId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        try {
            stringRedisTemplate.execute(
                    settleTokensScript,
                    List.of(key),
                    String.valueOf(nowMs),
                    String.valueOf(windowMs),
                    String.valueOf(completionTokens),
                    requestId
            );
        } catch (Exception ex) {
            logger.warn("Redis rate limit post-settlement unavailable for key {} (ignored): {}", key, ex.getMessage());
        }
    }

    private String extractClientIp(HttpServletRequest request) {
        if (request == null) {
            return "anonymous";
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return sanitizeKeySegment(first);
            }
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return sanitizeKeySegment(realIp.trim());
        }
        String remoteAddr = request.getRemoteAddr();
        return (remoteAddr == null || remoteAddr.isBlank()) ? "anonymous" : sanitizeKeySegment(remoteAddr.trim());
    }

    private String sanitizeKeySegment(String raw) {
        return raw.replaceAll("\\s+", "");
    }

    private long asLong(Object val, long fallback) {
        if (val instanceof Number number) {
            return number.longValue();
        }
        String str = asString(val, null);
        if (str == null) {
            return fallback;
        }
        try {
            return Long.parseLong(str.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private String asString(Object val, String fallback) {
        if (val == null) {
            return fallback;
        }
        if (val instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return val.toString();
    }
}
