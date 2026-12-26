package com.sreleaf.agent.dto;

public record KbDocumentUploadResponse(
        Long id,
        String fileName,
        Long fileSize,
        String status,
        Integer chunkCount,
        boolean duplicated,
        String message
) {
}
