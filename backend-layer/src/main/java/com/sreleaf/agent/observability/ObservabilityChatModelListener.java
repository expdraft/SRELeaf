package com.sreleaf.agent.observability;

import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ObservabilityChatModelListener implements ChatModelListener {

    private static final Logger logger = LoggerFactory.getLogger(ObservabilityChatModelListener.class);
    private static final String ATTR_START_NANOS = "sreleaf.startNanos";
    private static final String ATTR_TRACE_ID = "sreleaf.traceId";

    private final AiMetricsRecorder metricsRecorder;

    public ObservabilityChatModelListener(AiMetricsRecorder metricsRecorder) {
        this.metricsRecorder = metricsRecorder;
    }

    @Override
    public void onRequest(ChatModelRequestContext requestContext) {
        if (requestContext == null) {
            return;
        }
        requestContext.attributes().put(ATTR_START_NANOS, System.nanoTime());
        String traceId = TraceContext.getTraceId();
        if (traceId != null) {
            requestContext.attributes().put(ATTR_TRACE_ID, traceId);
        }
        String modelName = requestContext.chatRequest() != null ? requestContext.chatRequest().modelName() : "unknown";
        int messageCount = requestContext.chatRequest() != null && requestContext.chatRequest().messages() != null
                ? requestContext.chatRequest().messages().size() : 0;
        logger.debug("LLM request dispatched: provider={}, model={}, messages={}",
                requestContext.modelProvider(), modelName, messageCount);
    }

    @Override
    public void onResponse(ChatModelResponseContext responseContext) {
        if (responseContext == null) {
            return;
        }
        String traceId = extractTraceId(responseContext.attributes().get(ATTR_TRACE_ID));
        long elapsedMs = computeElapsedMs(responseContext.attributes().get(ATTR_START_NANOS));

        TraceContext.runWithTrace(traceId, () -> {
            ChatResponse chatResponse = responseContext.chatResponse();
            String modelName = resolveModelName(chatResponse, responseContext.chatRequest());
            TokenUsage usage = chatResponse != null ? chatResponse.tokenUsage() : null;
            long promptTokens = usage != null && usage.inputTokenCount() != null ? usage.inputTokenCount() : 0L;
            long completionTokens = usage != null && usage.outputTokenCount() != null ? usage.outputTokenCount() : 0L;
            long totalTokens = usage != null && usage.totalTokenCount() != null
                    ? usage.totalTokenCount() : (promptTokens + completionTokens);

            metricsRecorder.recordTokens(modelName, promptTokens, completionTokens);
            logger.info("LLM model response: model={}, elapsedMs={}, promptTokens={}, completionTokens={}, totalTokens={}",
                    modelName, elapsedMs, promptTokens, completionTokens, totalTokens);
        });
    }

    @Override
    public void onError(ChatModelErrorContext errorContext) {
        if (errorContext == null) {
            return;
        }
        String traceId = extractTraceId(errorContext.attributes().get(ATTR_TRACE_ID));
        long elapsedMs = computeElapsedMs(errorContext.attributes().get(ATTR_START_NANOS));
        String modelName = errorContext.chatRequest() != null ? errorContext.chatRequest().modelName() : "unknown";

        TraceContext.runWithTrace(traceId, () -> {
            Throwable err = errorContext.error();
            logger.warn("LLM model error: model={}, elapsedMs={}, error={}",
                    modelName, elapsedMs, err != null ? err.getClass().getSimpleName() + ": " + err.getMessage() : "unknown");
        });
    }

    private String resolveModelName(ChatResponse response, dev.langchain4j.model.chat.request.ChatRequest request) {
        if (response != null && response.modelName() != null && !response.modelName().isBlank()) {
            return response.modelName();
        }
        if (request != null && request.modelName() != null && !request.modelName().isBlank()) {
            return request.modelName();
        }
        return "unknown";
    }

    private String extractTraceId(Object attr) {
        return attr instanceof String str && !str.isBlank() ? str : TraceContext.getTraceId();
    }

    private long computeElapsedMs(Object startAttr) {
        if (startAttr instanceof Long startNanos) {
            return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        }
        return -1L;
    }
}
