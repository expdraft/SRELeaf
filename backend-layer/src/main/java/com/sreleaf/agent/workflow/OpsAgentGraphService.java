package com.sreleaf.agent.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.services.MemoryService;
import com.sreleaf.agent.services.ResilientChatService;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.scoring.ScoringModel;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.NodeOutput;
import org.bsc.langgraph4j.StateGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

@Service
public class OpsAgentGraphService {

    public static final String NODE_INTENT_ROUTER = "intentRouter";
    public static final String NODE_RAG_RETRIEVE = "ragRetrieve";
    public static final String NODE_RAG_GENERATE = "ragGenerate";
    public static final String NODE_CONFIDENCE_CHECK = "confidenceCheck";
    public static final String NODE_REWRITE_QUERY = "rewriteQuery";
    public static final String NODE_REJECT_FALLBACK = "rejectFallback";
    public static final String NODE_TOOL_EXECUTE = "toolExecute";
    public static final String NODE_DIRECT_CHAT = "directChat";

    private static final Logger logger = LoggerFactory.getLogger(OpsAgentGraphService.class);
    private static final int MAX_RETRIES = 1;
    private static final double MIN_RERANK_SCORE = 0.35;
    private static final int MAX_CONTEXT_CHUNKS = 5;
    private static final Pattern SCORE_PATTERN = Pattern.compile("(?i)score\"?\\s*[:=]\\s*([01](?:\\.\\d+)?)");

    private final ResilientChatService resilientChatService;
    private final MemoryService memoryService;
    private final ScoringModel scoringModel;
    private final AiMetricsRecorder metricsRecorder;
    private final ObjectMapper objectMapper;
    private final CompiledGraph<OpsAgentState> compiledGraph;

    public OpsAgentGraphService(ResilientChatService resilientChatService,
                                MemoryService memoryService,
                                ScoringModel scoringModel,
                                AiMetricsRecorder metricsRecorder,
                                ObjectMapper objectMapper) {
        this.resilientChatService = resilientChatService;
        this.memoryService = memoryService;
        this.scoringModel = scoringModel;
        this.metricsRecorder = metricsRecorder;
        this.objectMapper = objectMapper;
        this.compiledGraph = buildCompiledGraph();
    }

    public record AgentExecutionResult(
            String finalAnswer,
            String intent,
            String confidenceDecision,
            Double confidenceScore,
            int retryCount,
            String usedModel,
            boolean degraded,
            Long ragLatencyMs,
            List<TraceStep> traceSteps
    ) {
    }

    private CompiledGraph<OpsAgentState> buildCompiledGraph() {
        try {
            StateGraph<OpsAgentState> graph = new StateGraph<>(OpsAgentState.SCHEMA, OpsAgentState::new)
                    .addNode(NODE_INTENT_ROUTER, node_async(this::intentRouterNode))
                    .addNode(NODE_RAG_RETRIEVE, node_async(this::ragRetrieveNode))
                    .addNode(NODE_RAG_GENERATE, node_async(this::ragGenerateNode))
                    .addNode(NODE_CONFIDENCE_CHECK, node_async(this::confidenceCheckNode))
                    .addNode(NODE_REWRITE_QUERY, node_async(this::rewriteQueryNode))
                    .addNode(NODE_REJECT_FALLBACK, node_async(this::rejectFallbackNode))
                    .addNode(NODE_TOOL_EXECUTE, node_async(this::toolExecuteNode))
                    .addNode(NODE_DIRECT_CHAT, node_async(this::directChatNode))
                    .addEdge(START, NODE_INTENT_ROUTER)
                    .addConditionalEdges(
                            NODE_INTENT_ROUTER,
                            edge_async(this::routeByIntent),
                            Map.of(
                                    OpsAgentState.INTENT_RAG_KB, NODE_RAG_RETRIEVE,
                                    OpsAgentState.INTENT_OPS_TOOL, NODE_TOOL_EXECUTE,
                                    OpsAgentState.INTENT_DIRECT_CHAT, NODE_DIRECT_CHAT
                            )
                    )
                    .addEdge(NODE_RAG_RETRIEVE, NODE_RAG_GENERATE)
                    .addEdge(NODE_RAG_GENERATE, NODE_CONFIDENCE_CHECK)
                    .addConditionalEdges(
                            NODE_CONFIDENCE_CHECK,
                            edge_async(this::routeByConfidence),
                            Map.of(
                                    OpsAgentState.DECISION_PASS, END,
                                    OpsAgentState.DECISION_RETRY, NODE_REWRITE_QUERY,
                                    OpsAgentState.DECISION_REJECT, NODE_REJECT_FALLBACK
                            )
                    )
                    .addEdge(NODE_REWRITE_QUERY, NODE_RAG_RETRIEVE)
                    .addEdge(NODE_REJECT_FALLBACK, END)
                    .addEdge(NODE_TOOL_EXECUTE, END)
                    .addEdge(NODE_DIRECT_CHAT, END);
            return graph.compile();
        } catch (GraphStateException ex) {
            throw new IllegalStateException("Failed to compile OpsAgent LangGraph4j StateGraph", ex);
        }
    }

    public AgentExecutionResult execute(Long userId,
                                        Long sessionId,
                                        String memoryId,
                                        String query,
                                        Consumer<TraceStep> onStep) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put(OpsAgentState.USER_ID, userId);
        inputs.put(OpsAgentState.SESSION_ID, sessionId);
        inputs.put(OpsAgentState.MEMORY_ID, memoryId);
        inputs.put(OpsAgentState.ORIGINAL_QUERY, query);
        inputs.put(OpsAgentState.CURRENT_QUERY, query);
        inputs.put(OpsAgentState.RETRY_COUNT, 0);
        inputs.put(OpsAgentState.DEGRADED, false);

        OpsAgentState lastState = new OpsAgentState(inputs);
        int emittedSteps = 0;

        for (NodeOutput<OpsAgentState> output : compiledGraph.stream(inputs)) {
            if (output == null || output.state() == null) {
                continue;
            }
            lastState = output.state();
            List<TraceStep> allSteps = lastState.traceSteps();
            while (emittedSteps < allSteps.size()) {
                TraceStep step = allSteps.get(emittedSteps++);
                if (onStep != null) {
                    onStep.accept(step);
                }
            }
        }

        String finalAnswer = lastState.finalAnswer();
        if (finalAnswer == null || finalAnswer.isBlank()) {
            finalAnswer = lastState.draftAnswer();
        }
        return new AgentExecutionResult(
                finalAnswer != null ? finalAnswer : "",
                lastState.intent(),
                lastState.confidenceDecision(),
                lastState.confidenceScore(),
                lastState.retryCount(),
                lastState.usedModel(),
                lastState.degraded(),
                lastState.ragLatencyMs(),
                List.copyOf(lastState.traceSteps())
        );
    }

    private String routeByIntent(OpsAgentState state) {
        String intent = state.intent();
        if (OpsAgentState.INTENT_RAG_KB.equals(intent) || OpsAgentState.INTENT_OPS_TOOL.equals(intent)) {
            return intent;
        }
        return OpsAgentState.INTENT_DIRECT_CHAT;
    }

    private String routeByConfidence(OpsAgentState state) {
        String decision = state.confidenceDecision();
        if (OpsAgentState.DECISION_PASS.equals(decision)) {
            return OpsAgentState.DECISION_PASS;
        }
        if (OpsAgentState.DECISION_RETRY.equals(decision) && state.retryCount() < MAX_RETRIES) {
            return OpsAgentState.DECISION_RETRY;
        }
        return OpsAgentState.DECISION_REJECT;
    }

    private Map<String, Object> intentRouterNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        String query = state.currentQuery();
        String intent = classifyByRuleFirst(query);
        String usedModel = state.usedModel();
        boolean degraded = state.degraded();

        if (intent == null) {
            ResilientChatService.SyncChatResult res = resilientChatService.syncModelCall(INTENT_ROUTER_PROMPT, query);
            usedModel = res.modelName();
            degraded = res.degraded();
            intent = parseIntent(res.content(), query);
        }

        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_INTENT_ROUTER, elapsedNanos);
        logger.info("Agent node {} completed: intent={}, elapsedMs={}", NODE_INTENT_ROUTER, intent, elapsedMs);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.INTENT, intent);
        updates.put(OpsAgentState.USED_MODEL, usedModel);
        updates.put(OpsAgentState.DEGRADED, degraded);
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_INTENT_ROUTER, "识别为 " + intent, elapsedMs));
        return updates;
    }

    private Map<String, Object> ragRetrieveNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        String query = state.currentQuery();
        String userIdStr = state.userId() != null ? String.valueOf(state.userId()) : null;

        List<String> kbDocs = memoryService.searchKnowledgeBase(query);
        List<String> userMemories = userIdStr != null ? memoryService.searchUserMemories(userIdStr, query) : List.of();

        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (kbDocs != null) {
            kbDocs.stream().filter(s -> s != null && !s.isBlank()).forEach(merged::add);
        }
        if (userMemories != null) {
            userMemories.stream().filter(s -> s != null && !s.isBlank()).forEach(merged::add);
        }

        List<String> rawCandidates = new ArrayList<>(merged);
        List<String> ranked = rerankContexts(query, rawCandidates);

        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordRagRetrieval(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_RAG_RETRIEVE, elapsedNanos);
        Long prevRagMs = state.ragLatencyMs();
        long totalRagMs = (prevRagMs != null ? prevRagMs : 0L) + elapsedMs;

        String summary = String.format("召回 %d 条，ONNX 重排保留 %d 条", rawCandidates.size(), ranked.size());
        logger.info("Agent node {} completed: {}, elapsedMs={}", NODE_RAG_RETRIEVE, summary, elapsedMs);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.RETRIEVED_CONTEXTS, new ArrayList<>(ranked));
        updates.put(OpsAgentState.RAG_LATENCY_MS, totalRagMs);
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_RAG_RETRIEVE, summary, elapsedMs));
        return updates;
    }

    private Map<String, Object> ragGenerateNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        List<String> contexts = state.retrievedContexts();
        String draft = "";
        String usedModel = state.usedModel();
        boolean degraded = state.degraded();
        String summary;

        if (contexts.isEmpty()) {
            summary = "未检索到相关上下文，跳过生成进入自检";
        } else {
            StringBuilder prompt = new StringBuilder();
            prompt.append("用户问题：").append(state.originalQuery()).append("\n\n[Context]\n");
            for (int i = 0; i < contexts.size(); i++) {
                prompt.append(i + 1).append(". ").append(truncate(contexts.get(i), 1500)).append("\n");
            }
            ResilientChatService.SyncChatResult res = resilientChatService.syncModelCall(RAG_GENERATE_PROMPT, prompt.toString());
            draft = res.content();
            usedModel = res.modelName();
            degraded = degraded || res.degraded();
            summary = "基于 " + contexts.size() + " 条上下文生成草稿（模型: " + usedModel + "）";
        }

        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_RAG_GENERATE, elapsedNanos);
        logger.info("Agent node {} completed: {}, elapsedMs={}", NODE_RAG_GENERATE, summary, elapsedMs);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.DRAFT_ANSWER, draft);
        updates.put(OpsAgentState.USED_MODEL, usedModel);
        updates.put(OpsAgentState.DEGRADED, degraded);
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_RAG_GENERATE, summary, elapsedMs));
        return updates;
    }

    private Map<String, Object> confidenceCheckNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        List<String> contexts = state.retrievedContexts();
        String draft = state.draftAnswer();
        int retryCount = state.retryCount();
        double score;
        String decision;

        if (contexts.isEmpty() || draft == null || draft.isBlank()) {
            score = 0.0;
            decision = retryCount < MAX_RETRIES ? OpsAgentState.DECISION_RETRY : OpsAgentState.DECISION_REJECT;
        } else if (ResilientChatService.DEGRADED_MODEL_NAME.equals(state.usedModel())) {
            score = 0.5;
            decision = OpsAgentState.DECISION_PASS;
        } else {
            String checkInput = "用户问题：" + state.originalQuery()
                    + "\n\n召回片段数量：" + contexts.size()
                    + "\n召回片段摘要：\n" + buildContextDigest(contexts)
                    + "\n\n草稿回答：\n" + truncate(draft, 1500);
            ResilientChatService.SyncChatResult eval = resilientChatService.syncModelCall(CONFIDENCE_CHECK_PROMPT, checkInput);
            ConfidenceEval parsed = parseConfidence(eval.content(), draft);
            score = parsed.score();
            decision = parsed.decision();
            if (OpsAgentState.DECISION_RETRY.equals(decision) && retryCount >= MAX_RETRIES) {
                decision = OpsAgentState.DECISION_REJECT;
            }
        }

        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_CONFIDENCE_CHECK, elapsedNanos);
        String summary = String.format(Locale.ROOT, "置信度 %.2f -> %s", score, decision);
        logger.info("Agent node {} completed: {}, retryCount={}, elapsedMs={}",
                NODE_CONFIDENCE_CHECK, summary, retryCount, elapsedMs);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.CONFIDENCE_SCORE, score);
        updates.put(OpsAgentState.CONFIDENCE_DECISION, decision);
        if (OpsAgentState.DECISION_PASS.equals(decision)) {
            updates.put(OpsAgentState.FINAL_ANSWER, draft);
        }
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_CONFIDENCE_CHECK, summary, elapsedMs));
        return updates;
    }

    private Map<String, Object> rewriteQueryNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        int nextRetry = state.retryCount() + 1;
        String prompt = "原始问题：" + state.originalQuery() + "\n上次检索词：" + state.currentQuery();
        ResilientChatService.SyncChatResult res = resilientChatService.syncModelCall(REWRITE_QUERY_PROMPT, prompt);
        String rewritten = (res.content() != null && !res.content().isBlank()
                && !ResilientChatService.DEGRADED_MODEL_NAME.equals(res.modelName()))
                ? truncate(res.content().replaceAll("[\\r\\n]+", " ").trim(), 200)
                : state.originalQuery() + " 规范 配置 排查步骤";

        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_REWRITE_QUERY, elapsedNanos);
        String summary = "第 " + nextRetry + " 次改写检索词：" + truncate(rewritten, 40);
        logger.info("Agent node {} completed: {}, elapsedMs={}", NODE_REWRITE_QUERY, summary, elapsedMs);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.CURRENT_QUERY, rewritten);
        updates.put(OpsAgentState.RETRY_COUNT, nextRetry);
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_REWRITE_QUERY, summary, elapsedMs));
        return updates;
    }

    private Map<String, Object> rejectFallbackNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        String fallbackAnswer = String.format(
                "当前知识库与长期记忆中未检索到足够依据回答「%s」（已尝试 %d 次检索改写），为避免编造内部配置或故障结论，系统已启用安全拒答。\n\n"
                        + "建议后续排查方式：\n"
                        + "1. 在右侧「知识库管理」中上传对应的运维手册、架构文档或复盘记录（支持 .pdf/.md/.txt）；\n"
                        + "2. 如需查询实时运维工单或个人调用日志，可直接指明工单号、服务名或时间范围触发工具查询；\n"
                        + "3. 补充具体的报错堆栈、服务名称或环境信息后再次提问。",
                truncate(state.originalQuery(), 100),
                state.retryCount()
        );
        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_REJECT_FALLBACK, elapsedNanos);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.FINAL_ANSWER, fallbackAnswer);
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_REJECT_FALLBACK, "依据不足，返回安全拒答与排查建议", elapsedMs));
        return updates;
    }

    private Map<String, Object> toolExecuteNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        ResilientChatService.SyncChatResult res = resilientChatService.syncChat(
                state.memoryId(), TOOL_EXECUTE_PROMPT, state.originalQuery());
        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_TOOL_EXECUTE, elapsedNanos);
        String summary = "工具调用与汇总完成（模型: " + res.modelName() + "）";
        logger.info("Agent node {} completed: {}, degraded={}, elapsedMs={}",
                NODE_TOOL_EXECUTE, summary, res.degraded(), elapsedMs);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.FINAL_ANSWER, res.content());
        updates.put(OpsAgentState.USED_MODEL, res.modelName());
        updates.put(OpsAgentState.DEGRADED, state.degraded() || res.degraded());
        updates.put(OpsAgentState.CONFIDENCE_DECISION, OpsAgentState.DECISION_PASS);
        updates.put(OpsAgentState.CONFIDENCE_SCORE, 1.0);
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_TOOL_EXECUTE, summary, elapsedMs));
        return updates;
    }

    private Map<String, Object> directChatNode(OpsAgentState state) {
        long startNanos = System.nanoTime();
        ResilientChatService.SyncChatResult res = resilientChatService.syncModelCall(
                DIRECT_CHAT_PROMPT, state.originalQuery());
        long elapsedNanos = System.nanoTime() - startNanos;
        long elapsedMs = toMs(elapsedNanos);
        metricsRecorder.recordWorkflowNode(NODE_DIRECT_CHAT, elapsedNanos);
        String summary = "通用研发问答生成完成（模型: " + res.modelName() + "）";
        logger.info("Agent node {} completed: {}, degraded={}, elapsedMs={}",
                NODE_DIRECT_CHAT, summary, res.degraded(), elapsedMs);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(OpsAgentState.FINAL_ANSWER, res.content());
        updates.put(OpsAgentState.USED_MODEL, res.modelName());
        updates.put(OpsAgentState.DEGRADED, state.degraded() || res.degraded());
        updates.put(OpsAgentState.CONFIDENCE_DECISION, OpsAgentState.DECISION_PASS);
        updates.put(OpsAgentState.CONFIDENCE_SCORE, 1.0);
        updates.put(OpsAgentState.TRACE_STEPS, new TraceStep(NODE_DIRECT_CHAT, summary, elapsedMs));
        return updates;
    }

    private record ConfidenceEval(double score, String decision) {
    }

    private List<String> rerankContexts(String query, List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        try {
            List<TextSegment> segments = candidates.stream().map(TextSegment::from).toList();
            Response<List<Double>> scoredResp = scoringModel.scoreAll(segments, query);
            List<Double> scores = scoredResp != null ? scoredResp.content() : null;
            if (scores == null || scores.size() != candidates.size()) {
                return candidates.subList(0, Math.min(MAX_CONTEXT_CHUNKS, candidates.size()));
            }
            List<Map.Entry<String, Double>> pairs = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                double sc = scores.get(i) != null ? scores.get(i) : 0.0;
                if (sc >= MIN_RERANK_SCORE) {
                    pairs.add(Map.entry(candidates.get(i), sc));
                }
            }
            pairs.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed());
            double topScore = pairs.isEmpty() ? 0.0 : pairs.get(0).getValue();
            logger.debug("ONNX ScoringModel reranked {} candidates -> {} kept (topScore={})",
                    candidates.size(), Math.min(MAX_CONTEXT_CHUNKS, pairs.size()), String.format(Locale.ROOT, "%.3f", topScore));
            return pairs.stream()
                    .limit(MAX_CONTEXT_CHUNKS)
                    .map(Map.Entry::getKey)
                    .toList();
        } catch (Exception ex) {
            logger.warn("ONNX ScoringModel rerank failed, falling back to raw retrieval order: {}", ex.getMessage());
            return candidates.subList(0, Math.min(MAX_CONTEXT_CHUNKS, candidates.size()));
        }
    }

    private String classifyByRuleFirst(String query) {
        if (query == null || query.isBlank()) {
            return OpsAgentState.INTENT_DIRECT_CHAT;
        }
        String lower = query.toLowerCase(Locale.ROOT);
        if (lower.contains("ops-20") || lower.contains("工单") || lower.contains("ticket")
                || lower.contains("调用统计") || lower.contains("用量统计") || lower.contains("失败记录")
                || lower.contains("我的文档") || lower.contains("已就绪文档")) {
            return OpsAgentState.INTENT_OPS_TOOL;
        }
        return null;
    }

    private String parseIntent(String raw, String originalQuery) {
        if (raw != null) {
            String upper = raw.toUpperCase(Locale.ROOT);
            if (upper.contains(OpsAgentState.INTENT_OPS_TOOL)) {
                return OpsAgentState.INTENT_OPS_TOOL;
            }
            if (upper.contains(OpsAgentState.INTENT_RAG_KB)) {
                return OpsAgentState.INTENT_RAG_KB;
            }
            if (upper.contains(OpsAgentState.INTENT_DIRECT_CHAT)) {
                return OpsAgentState.INTENT_DIRECT_CHAT;
            }
        }
        String lower = originalQuery != null ? originalQuery.toLowerCase(Locale.ROOT) : "";
        if (lower.contains("知识库") || lower.contains("文档") || lower.contains("手册")
                || lower.contains("规范") || lower.contains("偏好") || lower.contains("记忆")
                || lower.contains("我们公司") || lower.contains("内部")) {
            return OpsAgentState.INTENT_RAG_KB;
        }
        return OpsAgentState.INTENT_DIRECT_CHAT;
    }

    private ConfidenceEval parseConfidence(String raw, String draft) {
        if (raw != null && !raw.isBlank()) {
            try {
                int start = raw.indexOf('{');
                int end = raw.lastIndexOf('}');
                if (start >= 0 && end > start) {
                    JsonNode node = objectMapper.readTree(raw.substring(start, end + 1));
                    double score = clamp01(node.path("score").asDouble(0.7));
                    String dec = node.path("decision").asText("").trim().toUpperCase(Locale.ROOT);
                    if (OpsAgentState.DECISION_PASS.equals(dec)
                            || OpsAgentState.DECISION_RETRY.equals(dec)
                            || OpsAgentState.DECISION_REJECT.equals(dec)) {
                        return new ConfidenceEval(score, dec);
                    }
                }
            } catch (Exception ignored) {
                // fallback to regex/keyword parsing
            }
            String upper = raw.toUpperCase(Locale.ROOT);
            double score = 0.7;
            Matcher m = SCORE_PATTERN.matcher(raw);
            if (m.find()) {
                try {
                    score = clamp01(Double.parseDouble(m.group(1)));
                } catch (NumberFormatException ignored) {
                    // keep default
                }
            }
            if (upper.contains(OpsAgentState.DECISION_PASS)) {
                return new ConfidenceEval(Math.max(score, 0.75), OpsAgentState.DECISION_PASS);
            }
            if (upper.contains(OpsAgentState.DECISION_RETRY)) {
                return new ConfidenceEval(Math.min(score, 0.55), OpsAgentState.DECISION_RETRY);
            }
            if (upper.contains(OpsAgentState.DECISION_REJECT)) {
                return new ConfidenceEval(Math.min(score, 0.35), OpsAgentState.DECISION_REJECT);
            }
        }
        if (draft != null && (draft.contains("未找到相关信息") || draft.contains("缺乏足够依据"))) {
            return new ConfidenceEval(0.3, OpsAgentState.DECISION_RETRY);
        }
        return new ConfidenceEval(0.75, OpsAgentState.DECISION_PASS);
    }

    private String buildContextDigest(List<String> contexts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(MAX_CONTEXT_CHUNKS, contexts.size()); i++) {
            sb.append(i + 1).append(") ").append(truncate(contexts.get(i), 1500)).append("\n");
        }
        return sb.toString();
    }

    private double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private long toMs(long nanos) {
        return Math.max(0L, nanos / 1_000_000L);
    }

    private String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() > maxLen ? text.substring(0, maxLen) + "..." : text;
    }

    private static final String INTENT_ROUTER_PROMPT = """
            你是 SRELeaf 意图路由器。请仅根据用户问题判断最合适的处理路径，只输出以下三个标签之一（不要输出多余解释）：
            - OPS_TOOL：涉及查询/创建运维工单（如 P0/P1 故障、服务 502/慢查询工单）、查询当前用户模型调用统计/错误日志、列出个人已上传知识库文档清单。
            - RAG_KB：涉及查询企业内部知识库文档、运维手册、发布回滚规范、团队架构资料或用户长期偏好/记忆。
            - DIRECT_CHAT：通用技术概念问答、代码编写、命令解释或一般研发咨询，不依赖企业私有文档或工单系统。
            """;

    private static final String RAG_GENERATE_PROMPT = """
            你是 SRELeaf 企业研发知识库助手。请严格仅基于提供的 [Context] 回答用户问题：
            1. 引用知识库片段时保留来源标识（如 [DocId: ... | Document: ...] 或 [Document: ...]）；
            2. 与用户提问语言保持一致，结构清晰、要点分明；
            3. 若 [Context] 中缺乏足够依据，必须明确说明“当前检索上下文中未找到相关信息”，严禁编造。
            """;

    private static final String CONFIDENCE_CHECK_PROMPT = """
            你是严格的 RAG 事实性自检评估器。请判断“草稿回答”是否被“召回片段”充分支持且准确回答了用户问题。
            仅输出一行 JSON，格式为：{"score":0.0到1.0,"decision":"PASS或RETRY或REJECT","reason":"简短中文原因"}
            判定规则：
            - PASS（score >= 0.7）：召回片段直接支撑回答，无编造。
            - RETRY（0.35 <= score < 0.7）：召回片段偏题、不完整或草稿提示未找到相关信息，改写检索词可能找到答案。
            - REJECT（score < 0.35）：完全无依据或明显存在臆测风险。
            """;

    private static final String REWRITE_QUERY_PROMPT = """
            你是检索词改写助手。请将用户的原始问题改写为更精确、更适合企业运维知识库语义检索的短查询词（保留关键术语与中英文专有名词），只输出改写后的查询词本身，不超过 60 字。
            """;

    private static final String TOOL_EXECUTE_PROMPT = """
            你是 SRELeaf 智能运维工具编排助手。请优先调用已注册的运维工单工具（queryOpsTickets/getTicketDetail/createOpsTicket）、个人可观测统计与知识库工具（getMyUsageAndErrors/listMyKnowledgeDocs）或 MCP 工具获取真实数据，再以清晰、结构化的中文（或与用户一致的语言）汇总回复，禁止编造工具未返回的数据。
            """;

    private static final String DIRECT_CHAT_PROMPT = """
            你是 SRELeaf 企业研发与智能运维助手。请直接给出专业、准确、结构化且可落地的技术回答，与用户提问语言保持一致，不编造企业内部私有配置或实时指标。
            """;
}
