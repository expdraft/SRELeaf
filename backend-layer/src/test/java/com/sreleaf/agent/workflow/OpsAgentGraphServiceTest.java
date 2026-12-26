package com.sreleaf.agent.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.services.MemoryService;
import com.sreleaf.agent.services.ResilientChatService;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.scoring.ScoringModel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpsAgentGraphServiceTest {

    private Queue<ResilientChatService.SyncChatResult> modelReplies;
    private ResilientChatService.SyncChatResult syncChatReply;
    private List<String> kbHits;
    private ScoringModel scoringModel;
    private SimpleMeterRegistry meterRegistry;
    private OpsAgentGraphService graphService;

    @BeforeEach
    void setUp() {
        modelReplies = new ArrayDeque<>();
        kbHits = List.of();
        scoringModel = mock(ScoringModel.class);
        meterRegistry = new SimpleMeterRegistry();

        ResilientChatService stubResilient = new ResilientChatService(null, null, null, null, null, null, null) {
            @Override
            public SyncChatResult syncChat(String memoryId, String systemPrompt, String query) {
                return syncChatReply;
            }

            @Override
            public SyncChatResult syncModelCall(String systemPrompt, String userPrompt) {
                return modelReplies.isEmpty()
                        ? new SyncChatResult("", "gpt-test", false)
                        : modelReplies.poll();
            }
        };

        MemoryService stubMemory = new MemoryService() {
            @Override
            public List<String> searchKnowledgeBase(String memory) {
                return kbHits;
            }

            @Override
            public List<String> searchUserMemories(String userId, String memory) {
                return List.of();
            }
        };

        graphService = new OpsAgentGraphService(
                stubResilient,
                stubMemory,
                scoringModel,
                new AiMetricsRecorder(meterRegistry),
                new ObjectMapper()
        );
    }

    @Test
    void opsToolIntentShouldRouteDirectlyToToolExecute() {
        syncChatReply = new ResilientChatService.SyncChatResult("找到 2 条 OPEN 工单", "gpt-test", false);

        List<String> emittedNodes = new ArrayList<>();
        OpsAgentGraphService.AgentExecutionResult result = graphService.execute(
                1L, 10L, "1:10", "帮我查一下当前 OPEN 状态的运维工单", step -> emittedNodes.add(step.node())
        );

        assertEquals(OpsAgentState.INTENT_OPS_TOOL, result.intent());
        assertEquals(List.of("intentRouter", "toolExecute"), emittedNodes);
        assertEquals("找到 2 条 OPEN 工单", result.finalAnswer());
    }

    @Test
    void ragPassPathShouldCompleteWithoutRetry() {
        modelReplies.add(new ResilientChatService.SyncChatResult("RAG_KB", "gpt-test", false));
        modelReplies.add(new ResilientChatService.SyncChatResult("超时阈值是 2750ms。", "gpt-test", false));
        modelReplies.add(new ResilientChatService.SyncChatResult("{\"score\":0.96,\"decision\":\"PASS\"}", "gpt-test", false));
        kbHits = List.of("[DocId: 1] 超时阈值 2750ms");
        when(scoringModel.scoreAll(anyList(), anyString())).thenReturn(Response.from(List.of(0.92)));

        OpsAgentGraphService.AgentExecutionResult result = graphService.execute(
                1L, 10L, "1:10", "根据知识库，超时阈值是多少？", null
        );

        assertEquals(OpsAgentState.INTENT_RAG_KB, result.intent());
        assertEquals(OpsAgentState.DECISION_PASS, result.confidenceDecision());
        assertEquals(0, result.retryCount());
        assertEquals("超时阈值是 2750ms。", result.finalAnswer());
        assertEquals(
                List.of("intentRouter", "ragRetrieve", "ragGenerate", "confidenceCheck"),
                result.traceSteps().stream().map(TraceStep::node).toList()
        );
    }

    @Test
    void ragMissingEvidenceShouldRetryAtMostOnceThenRejectFallback() {
        modelReplies.add(new ResilientChatService.SyncChatResult("RAG_KB", "gpt-test", false));
        modelReplies.add(new ResilientChatService.SyncChatResult("改写后的检索词", "gpt-test", false));
        kbHits = List.of();

        OpsAgentGraphService.AgentExecutionResult result = graphService.execute(
                1L, 10L, "1:10", "查询不存在的内部规范", null
        );

        assertEquals(OpsAgentState.DECISION_REJECT, result.confidenceDecision());
        assertEquals(1, result.retryCount());
        assertTrue(result.finalAnswer().contains("安全拒答"));
        assertEquals(
                List.of(
                        "intentRouter", "ragRetrieve", "ragGenerate", "confidenceCheck",
                        "rewriteQuery", "ragRetrieve", "ragGenerate", "confidenceCheck", "rejectFallback"
                ),
                result.traceSteps().stream().map(TraceStep::node).toList()
        );
        assertEquals(2L, meterRegistry.get(AiMetricsRecorder.METRIC_WORKFLOW_NODE)
                .tag("node", "ragRetrieve").timer().count());
    }
}
