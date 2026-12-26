package com.sreleaf.agent.dto;

public record ChatReplyResponse(
        Long sessionId,
        String sessionTitle,
        MessageResponse userMessage,
        MessageResponse assistantMessage
) {
}
