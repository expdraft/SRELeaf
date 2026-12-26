package com.sreleaf.agent.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sreleaf.agent.entity.ChatMessage;

import java.time.LocalDateTime;

public record MessageResponse(
        Long id,
        Long sessionId,
        String role,
        String content,
        Integer tokenCount,
        Long latencyMs,
        @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
        LocalDateTime createdAt
) {
    public static MessageResponse from(ChatMessage message) {
        return new MessageResponse(
                message.getId(),
                message.getSessionId(),
                message.getRole(),
                message.getContent(),
                message.getTokenCount(),
                message.getLatencyMs(),
                message.getCreatedAt()
        );
    }
}
