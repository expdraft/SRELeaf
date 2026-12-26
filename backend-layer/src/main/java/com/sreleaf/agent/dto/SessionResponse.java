package com.sreleaf.agent.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sreleaf.agent.entity.ChatSession;

import java.time.LocalDateTime;

public record SessionResponse(
        Long id,
        String title,
        @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
        LocalDateTime createdAt,
        @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
        LocalDateTime updatedAt
) {
    public static SessionResponse from(ChatSession session) {
        return new SessionResponse(
                session.getId(),
                session.getTitle(),
                session.getCreatedAt(),
                session.getUpdatedAt()
        );
    }
}
