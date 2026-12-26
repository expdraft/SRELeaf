package com.sreleaf.agent.dto;

import com.sreleaf.agent.entity.KbDocument;

import java.time.LocalDateTime;

public record KbDocumentResponse(
        Long id,
        String fileName,
        Long fileSize,
        String status,
        Integer chunkCount,
        String errorMsg,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static KbDocumentResponse from(KbDocument doc) {
        return new KbDocumentResponse(
                doc.getId(),
                doc.getFileName(),
                doc.getFileSize(),
                doc.getStatus(),
                doc.getChunkCount(),
                doc.getErrorMsg(),
                doc.getCreatedAt(),
                doc.getUpdatedAt()
        );
    }
}
