package com.sreleaf.agent.observability;

import org.slf4j.MDC;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class TraceContext {

    public static final String TRACE_ID_KEY = "traceId";
    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final int MAX_BOUND_ENTRIES = 2000;
    private static final ConcurrentHashMap<String, String> MEMORY_TRACE_MAP = new ConcurrentHashMap<>();

    private TraceContext() {
    }

    public static String generateTraceId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public static String getTraceId() {
        return MDC.get(TRACE_ID_KEY);
    }

    public static String getOrGenerateTraceId() {
        String existing = MDC.get(TRACE_ID_KEY);
        return (existing != null && !existing.isBlank()) ? existing : generateTraceId();
    }

    public static void bindMemoryTrace(String memoryId, String traceId) {
        if (memoryId == null || memoryId.isBlank() || traceId == null || traceId.isBlank()) {
            return;
        }
        if (MEMORY_TRACE_MAP.size() > MAX_BOUND_ENTRIES) {
            MEMORY_TRACE_MAP.clear();
        }
        MEMORY_TRACE_MAP.put(memoryId, traceId);
    }

    public static void clearMemoryTrace(String memoryId) {
        if (memoryId != null && !memoryId.isBlank()) {
            MEMORY_TRACE_MAP.remove(memoryId);
        }
    }

    public static String resolveTraceId(Object memoryId) {
        String existing = MDC.get(TRACE_ID_KEY);
        if (existing != null && !existing.isBlank()) {
            return existing;
        }
        if (memoryId != null) {
            String mapped = MEMORY_TRACE_MAP.get(memoryId.toString());
            if (mapped != null && !mapped.isBlank()) {
                return mapped;
            }
        }
        return null;
    }

    public static void runWithTrace(String traceId, Runnable action) {
        String previous = MDC.get(TRACE_ID_KEY);
        if (traceId != null && !traceId.isBlank()) {
            MDC.put(TRACE_ID_KEY, traceId);
        }
        try {
            action.run();
        } finally {
            if (previous != null) {
                MDC.put(TRACE_ID_KEY, previous);
            } else {
                MDC.remove(TRACE_ID_KEY);
            }
        }
    }
}
