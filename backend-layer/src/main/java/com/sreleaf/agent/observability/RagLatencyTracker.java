package com.sreleaf.agent.observability;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

@Component
public class RagLatencyTracker {

    private static final int MAX_ENTRIES = 1000;
    private final ConcurrentHashMap<String, Long> latestLatencyMsByMemoryId = new ConcurrentHashMap<>();

    public void record(String memoryId, long latencyMs) {
        if (memoryId == null || memoryId.isBlank()) {
            return;
        }
        if (latestLatencyMsByMemoryId.size() > MAX_ENTRIES) {
            latestLatencyMsByMemoryId.clear();
        }
        latestLatencyMsByMemoryId.put(memoryId, Math.max(0L, latencyMs));
    }

    public Long consume(String memoryId) {
        if (memoryId == null || memoryId.isBlank()) {
            return null;
        }
        return latestLatencyMsByMemoryId.remove(memoryId);
    }
}
