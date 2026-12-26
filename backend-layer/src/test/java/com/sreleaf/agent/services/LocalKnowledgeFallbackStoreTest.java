package com.sreleaf.agent.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LocalKnowledgeFallbackStoreTest {

    private LocalKnowledgeFallbackStore store;

    @BeforeEach
    void setUp() {
        store = new LocalKnowledgeFallbackStore();
        store.replaceDocChunks(10L, List.of(
                "[DocId: 10 | User: 1 | Document: release-runbook.md | Section 1/1] "
                        + "核心降级开关 SRELEAF-ZETA-9482 默认超时阈值 2750ms，值班群 SRE-TITAN-ONCALL。"
        ));
    }

    @Test
    void shouldMatchRelevantInternalCodeAndKeywords() {
        List<String> hits = store.search("SRELEAF-ZETA-9482 的默认超时阈值是多少？", 5);
        assertEquals(1, hits.size());
        assertTrue(hits.get(0).contains("2750ms"));
    }

    @Test
    void shouldReturnEmptyForUnrelatedFictionalQuery() {
        List<String> hits = store.search("量子网关 Q-999999 的火星机房机柜编号是多少？", 5);
        assertTrue(hits.isEmpty());
    }

    @Test
    void shouldClearChunksWhenDocumentIsRemoved() {
        store.removeDoc(10L);
        List<String> hits = store.search("SRELEAF-ZETA-9482", 5);
        assertTrue(hits.isEmpty());
    }
}
