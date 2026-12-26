package com.sreleaf.agent.dto;

import java.util.List;

public record KbDocumentPageResponse(
        List<KbDocumentResponse> records,
        long total,
        int page,
        int size
) {
}
