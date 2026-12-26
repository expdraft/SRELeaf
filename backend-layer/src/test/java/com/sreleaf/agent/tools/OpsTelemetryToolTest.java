package com.sreleaf.agent.tools;

import com.sreleaf.agent.entity.KbDocument;
import com.sreleaf.agent.mapper.KbDocumentMapper;
import com.sreleaf.agent.mapper.LlmAuditLogMapper;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.security.UserContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpsTelemetryToolTest {

    private LlmAuditLogMapper llmAuditLogMapper;
    private KbDocumentMapper kbDocumentMapper;
    private OpsTelemetryTool opsTelemetryTool;

    @BeforeEach
    void setUp() {
        UserContext.clear();
        llmAuditLogMapper = mock(LlmAuditLogMapper.class);
        kbDocumentMapper = mock(KbDocumentMapper.class);
        ToolAuditSupport auditSupport = new ToolAuditSupport(new AiMetricsRecorder(new SimpleMeterRegistry()));
        opsTelemetryTool = new OpsTelemetryTool(llmAuditLogMapper, kbDocumentMapper, auditSupport);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void getMyUsageAndErrorsShouldResolveUserIdFromMemoryIdAcrossThreads() {
        when(llmAuditLogMapper.selectUserRecentSummary(eq(42L), any())).thenReturn(Map.of(
                "totalRequests", 5L,
                "successRequests", 5L,
                "errorRequests", 0L,
                "rateLimitedRequests", 0L,
                "totalTokens", 1200L,
                "avgTtftMs", 450.0,
                "avgLatencyMs", 800.0,
                "cacheHits", 2L,
                "degradedCount", 0L
        ));
        when(llmAuditLogMapper.selectRecentFailures(eq(42L), any(), eq(5))).thenReturn(List.of());

        // UserContext ThreadLocal is intentionally empty to simulate async tool thread
        String summary = opsTelemetryTool.getMyUsageAndErrors(24, "42:108");

        assertTrue(summary.contains("总请求数：5"));
        assertTrue(summary.contains("1200"));
        assertTrue(summary.contains("命中率 40.0%"));
        verify(llmAuditLogMapper).selectUserRecentSummary(eq(42L), any());
    }

    @Test
    void getMyUsageAndErrorsShouldRejectOutOfRangeHours() {
        String tooSmall = opsTelemetryTool.getMyUsageAndErrors(0, "42:108");
        String tooLarge = opsTelemetryTool.getMyUsageAndErrors(200, "42:108");

        assertTrue(tooSmall.contains("参数校验失败"));
        assertTrue(tooLarge.contains("参数校验失败"));
        verify(llmAuditLogMapper, never()).selectUserRecentSummary(any(), any());
    }

    @Test
    void listMyKnowledgeDocsShouldReturnReadyDocsForResolvedUser() {
        KbDocument doc = new KbDocument();
        doc.setId(7L);
        doc.setUserId(42L);
        doc.setFileName("redis-ops-guide.md");
        doc.setFileSize(2048L);
        doc.setChunkCount(4);
        doc.setStatus(KbDocument.STATUS_READY);
        doc.setUpdatedAt(LocalDateTime.of(2026, 12, 20, 12, 0));
        when(kbDocumentMapper.selectList(any())).thenReturn(List.of(doc));

        String res = opsTelemetryTool.listMyKnowledgeDocs("42:108");

        assertTrue(res.contains("redis-ops-guide.md"));
        assertTrue(res.contains("切片数=4"));
    }
}
