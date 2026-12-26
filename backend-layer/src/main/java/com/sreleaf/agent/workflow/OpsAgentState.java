package com.sreleaf.agent.workflow;

import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;
import org.bsc.langgraph4j.state.Channels;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class OpsAgentState extends AgentState {

    public static final String USER_ID = "userId";
    public static final String SESSION_ID = "sessionId";
    public static final String MEMORY_ID = "memoryId";
    public static final String ORIGINAL_QUERY = "originalQuery";
    public static final String CURRENT_QUERY = "currentQuery";
    public static final String INTENT = "intent";
    public static final String RETRIEVED_CONTEXTS = "retrievedContexts";
    public static final String DRAFT_ANSWER = "draftAnswer";
    public static final String CONFIDENCE_SCORE = "confidenceScore";
    public static final String CONFIDENCE_DECISION = "confidenceDecision";
    public static final String RETRY_COUNT = "retryCount";
    public static final String FINAL_ANSWER = "finalAnswer";
    public static final String TRACE_STEPS = "traceSteps";
    public static final String USED_MODEL = "usedModel";
    public static final String DEGRADED = "degraded";
    public static final String RAG_LATENCY_MS = "ragLatencyMs";

    public static final String INTENT_RAG_KB = "RAG_KB";
    public static final String INTENT_OPS_TOOL = "OPS_TOOL";
    public static final String INTENT_DIRECT_CHAT = "DIRECT_CHAT";

    public static final String DECISION_PASS = "PASS";
    public static final String DECISION_RETRY = "RETRY";
    public static final String DECISION_REJECT = "REJECT";

    public static final Map<String, Channel<?>> SCHEMA = Map.of(
            TRACE_STEPS, Channels.appenderWithDuplicate(ArrayList::new)
    );

    public OpsAgentState(Map<String, Object> initData) {
        super(initData);
    }

    public Long userId() {
        Object v = value(USER_ID).orElse(null);
        return v instanceof Number n ? n.longValue() : null;
    }

    public Long sessionId() {
        Object v = value(SESSION_ID).orElse(null);
        return v instanceof Number n ? n.longValue() : null;
    }

    public String memoryId() {
        return this.<String>value(MEMORY_ID).orElse("");
    }

    public String originalQuery() {
        return this.<String>value(ORIGINAL_QUERY).orElse("");
    }

    public String currentQuery() {
        String current = this.<String>value(CURRENT_QUERY).orElse("");
        return current.isBlank() ? originalQuery() : current;
    }

    public String intent() {
        return this.<String>value(INTENT).orElse(INTENT_DIRECT_CHAT);
    }

    @SuppressWarnings("unchecked")
    public List<String> retrievedContexts() {
        Object v = value(RETRIEVED_CONTEXTS).orElse(null);
        if (v instanceof List<?> list) {
            return (List<String>) list;
        }
        return List.of();
    }

    public String draftAnswer() {
        return this.<String>value(DRAFT_ANSWER).orElse("");
    }

    public Double confidenceScore() {
        Object v = value(CONFIDENCE_SCORE).orElse(null);
        return v instanceof Number n ? n.doubleValue() : 0.0;
    }

    public String confidenceDecision() {
        return this.<String>value(CONFIDENCE_DECISION).orElse(DECISION_REJECT);
    }

    public Integer retryCount() {
        Object v = value(RETRY_COUNT).orElse(null);
        return v instanceof Number n ? n.intValue() : 0;
    }

    public String finalAnswer() {
        return this.<String>value(FINAL_ANSWER).orElse("");
    }

    @SuppressWarnings("unchecked")
    public List<TraceStep> traceSteps() {
        Object v = value(TRACE_STEPS).orElse(null);
        if (v instanceof List<?> list) {
            return (List<TraceStep>) list;
        }
        return List.of();
    }

    public String usedModel() {
        return this.<String>value(USED_MODEL).orElse("unknown");
    }

    public boolean degraded() {
        Object v = value(DEGRADED).orElse(Boolean.FALSE);
        return v instanceof Boolean b && b;
    }

    public Long ragLatencyMs() {
        Object v = value(RAG_LATENCY_MS).orElse(null);
        return v instanceof Number n ? n.longValue() : null;
    }
}
