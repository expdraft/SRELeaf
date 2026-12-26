package com.sreleaf.agent.controller;

import com.sreleaf.agent.common.Result;
import com.sreleaf.agent.dto.KbDocumentPageResponse;
import com.sreleaf.agent.dto.KbDocumentResponse;
import com.sreleaf.agent.dto.KbDocumentUploadResponse;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.services.KnowledgeBaseService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/kb/documents")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

    public KnowledgeBaseController(KnowledgeBaseService knowledgeBaseService) {
        this.knowledgeBaseService = knowledgeBaseService;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KbDocumentUploadResponse> upload(@RequestParam("file") MultipartFile file) {
        Long userId = UserContext.requireUserId();
        return Result.ok(knowledgeBaseService.uploadDocument(userId, file));
    }

    @GetMapping
    public Result<KbDocumentPageResponse> list(@RequestParam(defaultValue = "1") int page,
                                               @RequestParam(defaultValue = "20") int size) {
        Long userId = UserContext.requireUserId();
        return Result.ok(knowledgeBaseService.listDocuments(userId, page, size));
    }

    @GetMapping("/{id}")
    public Result<KbDocumentResponse> get(@PathVariable("id") Long id) {
        Long userId = UserContext.requireUserId();
        return Result.ok(knowledgeBaseService.getDocument(userId, id));
    }

    @PostMapping("/{id}/retry")
    public Result<KbDocumentResponse> retry(@PathVariable("id") Long id) {
        Long userId = UserContext.requireUserId();
        return Result.ok(knowledgeBaseService.retryDocument(userId, id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable("id") Long id) {
        Long userId = UserContext.requireUserId();
        knowledgeBaseService.deleteDocument(userId, id);
        return Result.ok();
    }
}
