package com.sreleaf.agent.dto;

public record ChatStreamRequest(
        Long sessionId,
        String query,
        String mode
) {
    public String resolvedMode() {
        return (mode != null && "agent".equalsIgnoreCase(mode.trim())) ? "agent" : "fast";
    }
}
