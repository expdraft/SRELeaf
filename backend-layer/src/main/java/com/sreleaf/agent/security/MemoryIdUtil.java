package com.sreleaf.agent.security;

public final class MemoryIdUtil {

    private static final String DELIMITER = ":";

    private MemoryIdUtil() {
    }

    public static String format(Long userId, Long sessionId) {
        if (userId == null || sessionId == null) {
            throw new IllegalArgumentException("userId and sessionId must not be null");
        }
        return userId + DELIMITER + sessionId;
    }

    public static String extractUserId(Object chatMemoryId) {
        if (chatMemoryId == null) {
            return null;
        }
        String raw = chatMemoryId.toString().trim();
        if (raw.isEmpty()) {
            return null;
        }
        int idx = raw.indexOf(DELIMITER);
        String candidate = idx >= 0 ? raw.substring(0, idx).trim() : raw;
        return candidate.isEmpty() ? null : candidate;
    }
}
