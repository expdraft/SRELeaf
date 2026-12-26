package com.sreleaf.agent.services;

import com.sreleaf.agent.entity.KbDocument;
import com.sreleaf.agent.mapper.KbDocumentMapper;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FilesProcessorWarmUpTest {

    @TempDir
    Path tempDir;

    @Test
    void warmUpLocalFallbackIndexShouldReloadReadyDocumentsFromDisk() throws Exception {
        Path mdFile = tempDir.resolve("ops-guide.md");
        String content = "\uFEFF# Redis Runbook\n\n开关代号 SRELEAF-OMEGA-7788 超时阈值为 3200ms。";
        Files.writeString(mdFile, content, StandardCharsets.UTF_8);

        KbDocument doc = new KbDocument();
        doc.setId(99L);
        doc.setUserId(7L);
        doc.setFileName("ops-guide.md");
        doc.setStoragePath(mdFile.toString());
        doc.setStatus(KbDocument.STATUS_READY);

        KbDocumentMapper mapper = mock(KbDocumentMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(doc));

        LocalKnowledgeFallbackStore fallbackStore = new LocalKnowledgeFallbackStore();
        FilesProcessor processor = new FilesProcessor(
                mapper,
                new MemoryService(),
                fallbackStore,
                new AiMetricsRecorder(new SimpleMeterRegistry())
        );

        processor.warmUpLocalFallbackIndex();

        List<String> hits = fallbackStore.search("SRELEAF-OMEGA-7788 超时阈值", 5);
        assertEquals(1, hits.size());
        assertTrue(hits.get(0).contains("[DocId: 99 | User: 7 | Document: ops-guide.md | Section 1/1]"));
        assertTrue(hits.get(0).contains("3200ms"));
    }
}
