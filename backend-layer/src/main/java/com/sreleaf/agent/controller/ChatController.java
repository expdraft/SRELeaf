package com.sreleaf.agent.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sreleaf.agent.cache.CacheHitType;
import com.sreleaf.agent.cache.CacheLookupResult;
import com.sreleaf.agent.cache.SemanticCacheService;
import com.sreleaf.agent.common.BusinessException;
import com.sreleaf.agent.common.Result;
import com.sreleaf.agent.dto.ChatReplyResponse;
import com.sreleaf.agent.dto.ChatRequest;
import com.sreleaf.agent.dto.ChatStreamRequest;
import com.sreleaf.agent.dto.MessageResponse;
import com.sreleaf.agent.entity.ChatMessage;
import com.sreleaf.agent.entity.ChatSession;
import com.sreleaf.agent.entity.LlmAuditLog;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.observability.RagLatencyTracker;
import com.sreleaf.agent.observability.TraceContext;
import com.sreleaf.agent.ratelimit.RateLimit;
import com.sreleaf.agent.ratelimit.RateLimitService;
import com.sreleaf.agent.security.MemoryIdUtil;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.services.AuditLogService;
import com.sreleaf.agent.services.ResilientChatService;
import com.sreleaf.agent.services.SessionService;
import com.sreleaf.agent.workflow.OpsAgentGraphService;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@RestController
public class ChatController {

    private static final Logger logger = LoggerFactory.getLogger(ChatController.class);
    private static final long SSE_TIMEOUT_MS = 120_000L;
    private static final String CHAT_RATE_LIMIT_KEY_PREFIX = "ops:rl";
    private static final int CHAT_RATE_LIMIT_WINDOW_SECONDS = 60;

    @Autowired
    private ResilientChatService resilientChatService;

    @Autowired
    private SemanticCacheService semanticCacheService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private RateLimitService rateLimitService;

    @Autowired
    private AiMetricsRecorder aiMetricsRecorder;

    @Autowired
    private AuditLogService auditLogService;

    @Autowired
    private RagLatencyTracker ragLatencyTracker;

    @Autowired
    private OpsAgentGraphService opsAgentGraphService;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    @Qualifier("chatStreamExecutor")
    private ThreadPoolTaskExecutor chatStreamExecutor;

    @RateLimit(rpm = 20, tpm = 20000, windowSeconds = CHAT_RATE_LIMIT_WINDOW_SECONDS, keyPrefix = CHAT_RATE_LIMIT_KEY_PREFIX)
    @PostMapping(value = "/api/v1/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody ChatStreamRequest request,
                                 HttpServletRequest httpRequest,
                                 HttpServletResponse httpResponse) {
        if (request == null || request.query() == null || request.query().trim().isEmpty()) {
            throw new BusinessException(400, "提问内容不能为空");
        }
        String query = request.query().trim();
        String mode = request.resolvedMode();
        Long userId = UserContext.requireUserId();
        String traceId = TraceContext.getOrGenerateTraceId();
        String rateLimitKey = rateLimitService.resolveRateLimitKey(CHAT_RATE_LIMIT_KEY_PREFIX, userId, httpRequest);

        ChatSession session = (request.sessionId() != null)
                ? sessionService.requireOwnedSession(userId, request.sessionId())
                : sessionService.createSession(userId, null);

        ChatMessage userMessage = sessionService.recordUserMessageAndAutoTitle(session, query);
        String memoryId = MemoryIdUtil.format(userId, session.getId());

        httpResponse.setHeader("Cache-Control", "no-cache, no-transform");
        httpResponse.setHeader("X-Accel-Buffering", "no");

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicBoolean emitterActive = new AtomicBoolean(true);
        AtomicBoolean finalized = new AtomicBoolean(false);

        emitter.onCompletion(() -> emitterActive.set(false));
        emitter.onTimeout(() -> {
            TraceContext.runWithTrace(traceId, () ->
                    logger.warn("SSE stream timed out for session {} (user {})", session.getId(), userId));
            safeComplete(emitter, emitterActive);
        });
        emitter.onError(ex -> {
            emitterActive.set(false);
            TraceContext.runWithTrace(traceId, () ->
                    logger.debug("SSE emitter closed with error for session {}: {}", session.getId(), ex.getMessage()));
        });

        try {
            chatStreamExecutor.execute(() -> runStreamChat(
                    emitter, emitterActive, finalized,
                    traceId, userId, rateLimitKey, session, userMessage, memoryId, query, mode
            ));
        } catch (RejectedExecutionException ex) {
            safeComplete(emitter, emitterActive);
            throw new BusinessException(503, "当前流式对话请求繁忙，请稍后重试");
        }

        return emitter;
    }

    @PostMapping("/api/v1/sessions/{sessionId}/chat")
    public Result<ChatReplyResponse> chatInSession(@PathVariable("sessionId") Long sessionId,
                                                   @RequestBody ChatRequest request) {
        String query = request != null ? request.query() : null;
        return Result.ok(executeSyncChat(sessionId, query));
    }

    private void runStreamChat(SseEmitter emitter,
                               AtomicBoolean emitterActive,
                               AtomicBoolean finalized,
                               String traceId,
                               Long userId,
                               String rateLimitKey,
                               ChatSession session,
                               ChatMessage userMessage,
                               String memoryId,
                               String query,
                               String mode) {
        long startNanos = System.nanoTime();
        UserContext.setUserId(userId);
        TraceContext.runWithTrace(traceId, () -> {
            try {
                Map<String, Object> sessionEvent = new LinkedHashMap<>();
                sessionEvent.put("type", "session");
                sessionEvent.put("sessionId", session.getId());
                sessionEvent.put("sessionTitle", session.getTitle());
                sessionEvent.put("userMessageId", userMessage.getId());
                sessionEvent.put("traceId", traceId);
                sessionEvent.put("mode", mode);
                safeSend(emitter, emitterActive, sessionEvent);

                if ("agent".equals(mode)) {
                    runAgentGraphStream(emitter, emitterActive, finalized, startNanos,
                            traceId, userId, rateLimitKey, session, memoryId, query);
                    return;
                }

                CacheLookupResult cacheResult = semanticCacheService.lookup(userId, query);
                if (cacheResult.hit()) {
                    String cachedReply = cacheResult.response();
                    long latencyMs = elapsedMs(startNanos);
                    String hitType = cacheResult.hitType().name();
                    safeSend(emitter, emitterActive, Map.of("type", "token", "content", cachedReply));
                    ChatMessage assistantMessage = sessionService.recordAssistantMessage(session, cachedReply, null, latencyMs);

                    if (finalized.compareAndSet(false, true)) {
                        aiMetricsRecorder.recordLlmRequest("cache", LlmAuditLog.STATUS_SUCCESS, hitType, false);
                        aiMetricsRecorder.recordTtft("cache", latencyMs);
                        aiMetricsRecorder.recordLatency("cache", hitType, latencyMs);
                        auditLogService.recordAsync(buildAuditLog(
                                traceId, userId, session.getId(), "cache",
                                0, 0, 0, latencyMs, latencyMs, 0L,
                                hitType, false, LlmAuditLog.STATUS_SUCCESS, null
                        ));

                        Map<String, Object> doneEvent = new LinkedHashMap<>();
                        doneEvent.put("type", "done");
                        doneEvent.put("sessionId", session.getId());
                        doneEvent.put("sessionTitle", session.getTitle());
                        doneEvent.put("messageId", assistantMessage.getId());
                        doneEvent.put("traceId", traceId);
                        doneEvent.put("latencyMs", latencyMs);
                        doneEvent.put("ttftMs", latencyMs);
                        doneEvent.put("cached", true);
                        doneEvent.put("cacheHit", hitType);
                        if (cacheResult.similarity() != null) {
                            doneEvent.put("similarity", cacheResult.similarity());
                        }
                        safeSend(emitter, emitterActive, doneEvent);
                        safeComplete(emitter, emitterActive);
                    }
                    return;
                }

                StringBuilder fullResponse = new StringBuilder();
                AtomicLong ttftMs = new AtomicLong(-1L);
                TraceContext.bindMemoryTrace(memoryId, traceId);

                resilientChatService.streamChat(
                        memoryId,
                        SYSTEM_PROMPT,
                        query,
                        new ResilientChatService.StreamCallbacks(
                                metaEvent -> TraceContext.runWithTrace(traceId, () -> safeSend(emitter, emitterActive, metaEvent)),
                                token -> {
                                    if (token == null || token.isEmpty()) {
                                        return;
                                    }
                                    ttftMs.compareAndSet(-1L, elapsedMs(startNanos));
                                    fullResponse.append(token);
                                    if (emitterActive.get()) {
                                        safeSend(emitter, emitterActive, Map.of("type", "token", "content", token));
                                    }
                                },
                                (chatResponse, usedModel, degraded) -> TraceContext.runWithTrace(traceId, () -> {
                                    if (!finalized.compareAndSet(false, true)) {
                                        return;
                                    }
                                    try {
                                        long latencyMs = elapsedMs(startNanos);
                                        long recordedTtft = ttftMs.get() >= 0 ? ttftMs.get() : latencyMs;
                                        Long ragLatencyMs = ragLatencyTracker.consume(memoryId);
                                        String finalContent = resolveFinalContent(fullResponse, chatResponse);
                                        boolean isStaticFallback = ResilientChatService.DEGRADED_MODEL_NAME.equals(usedModel);
                                        boolean hasRealUsage = hasRealTokenUsage(chatResponse);
                                        int promptTokens = extractPromptTokens(chatResponse, query, isStaticFallback);
                                        int completionTokens = extractCompletionTokensInt(chatResponse, finalContent, usedModel);
                                        Integer totalTokens = extractTokenCount(chatResponse);
                                        int resolvedTotalTokens = (totalTokens != null && totalTokens > 0)
                                                ? totalTokens : (promptTokens + completionTokens);

                                        ChatMessage assistantMessage = sessionService.recordAssistantMessage(
                                                session, finalContent, resolvedTotalTokens > 0 ? resolvedTotalTokens : null, latencyMs);
                                        if (!isStaticFallback) {
                                            rateLimitService.recordCompletionTokens(
                                                    rateLimitKey, CHAT_RATE_LIMIT_WINDOW_SECONDS, completionTokens);
                                            if (!hasRealUsage && (promptTokens > 0 || completionTokens > 0)) {
                                                aiMetricsRecorder.recordTokens(usedModel, promptTokens, completionTokens);
                                            }
                                            if (!finalContent.isEmpty()) {
                                                semanticCacheService.putAsync(userId, query, finalContent);
                                            }
                                        }

                                        aiMetricsRecorder.recordLlmRequest(usedModel, LlmAuditLog.STATUS_SUCCESS, CacheHitType.NONE.name(), degraded);
                                        aiMetricsRecorder.recordTtft(usedModel, recordedTtft);
                                        aiMetricsRecorder.recordLatency(usedModel, CacheHitType.NONE.name(), latencyMs);
                                        auditLogService.recordAsync(buildAuditLog(
                                                traceId, userId, session.getId(), usedModel,
                                                promptTokens, completionTokens, resolvedTotalTokens,
                                                recordedTtft, latencyMs, ragLatencyMs,
                                                CacheHitType.NONE.name(), degraded, LlmAuditLog.STATUS_SUCCESS, null
                                        ));

                                        logger.info("SSE chat completed: userId={}, sessionId={}, model={}, degraded={}, ttftMs={}, latencyMs={}, ragMs={}, totalTokens={}",
                                                userId, session.getId(), usedModel, degraded, recordedTtft, latencyMs, ragLatencyMs, resolvedTotalTokens);

                                        Map<String, Object> doneEvent = new LinkedHashMap<>();
                                        doneEvent.put("type", "done");
                                        doneEvent.put("sessionId", session.getId());
                                        doneEvent.put("sessionTitle", session.getTitle());
                                        doneEvent.put("messageId", assistantMessage.getId());
                                        doneEvent.put("traceId", traceId);
                                        doneEvent.put("latencyMs", latencyMs);
                                        doneEvent.put("ttftMs", recordedTtft);
                                        doneEvent.put("cacheHit", CacheHitType.NONE.name());
                                        doneEvent.put("model", usedModel);
                                        doneEvent.put("degraded", degraded);
                                        if (resolvedTotalTokens > 0) {
                                            doneEvent.put("tokenCount", resolvedTotalTokens);
                                        }
                                        safeSend(emitter, emitterActive, doneEvent);
                                    } catch (Exception ex) {
                                        logger.error("Failed to finalize SSE chat response for session {}", session.getId(), ex);
                                        safeSend(emitter, emitterActive, Map.of("type", "error", "message", "保存对话结果失败，请稍后重试"));
                                    } finally {
                                        TraceContext.clearMemoryTrace(memoryId);
                                        safeComplete(emitter, emitterActive);
                                    }
                                }),
                                err -> TraceContext.runWithTrace(traceId, () -> {
                                    if (!finalized.compareAndSet(false, true)) {
                                        return;
                                    }
                                    TraceContext.clearMemoryTrace(memoryId);
                                    long latencyMs = elapsedMs(startNanos);
                                    Long recordedTtft = ttftMs.get() >= 0 ? ttftMs.get() : null;
                                    Long ragLatencyMs = ragLatencyTracker.consume(memoryId);
                                    aiMetricsRecorder.recordLlmRequest("unknown", LlmAuditLog.STATUS_ERROR, CacheHitType.NONE.name(), false);
                                    aiMetricsRecorder.recordLatency("unknown", CacheHitType.NONE.name(), latencyMs);
                                    auditLogService.recordAsync(buildAuditLog(
                                            traceId, userId, session.getId(), "unknown",
                                            0, 0, 0, recordedTtft, latencyMs, ragLatencyMs,
                                            CacheHitType.NONE.name(), false, LlmAuditLog.STATUS_ERROR, buildFriendlyError(err)
                                    ));
                                    logger.error("SSE chat stream failed for session {} (user {})", session.getId(), userId, err);
                                    safeSend(emitter, emitterActive, Map.of("type", "error", "message", buildFriendlyError(err)));
                                    safeComplete(emitter, emitterActive);
                                })
                        )
                );
            } catch (Throwable ex) {
                TraceContext.clearMemoryTrace(memoryId);
                if (finalized.compareAndSet(false, true)) {
                    long latencyMs = elapsedMs(startNanos);
                    Long ragLatencyMs = ragLatencyTracker.consume(memoryId);
                    aiMetricsRecorder.recordLlmRequest("unknown", LlmAuditLog.STATUS_ERROR, CacheHitType.NONE.name(), false);
                    aiMetricsRecorder.recordLatency("unknown", CacheHitType.NONE.name(), latencyMs);
                    auditLogService.recordAsync(buildAuditLog(
                            traceId, userId, session.getId(), "unknown",
                            0, 0, 0, null, latencyMs, ragLatencyMs,
                            CacheHitType.NONE.name(), false, LlmAuditLog.STATUS_ERROR, buildFriendlyError(ex)
                    ));
                    logger.error("Unexpected error starting SSE chat stream for session {} (user {})", session.getId(), userId, ex);
                    safeSend(emitter, emitterActive, Map.of("type", "error", "message", buildFriendlyError(ex)));
                    safeComplete(emitter, emitterActive);
                }
            } finally {
                UserContext.clear();
            }
        });
    }

    private void runAgentGraphStream(SseEmitter emitter,
                                     AtomicBoolean emitterActive,
                                     AtomicBoolean finalized,
                                     long startNanos,
                                     String traceId,
                                     Long userId,
                                     String rateLimitKey,
                                     ChatSession session,
                                     String memoryId,
                                     String query) {
        TraceContext.bindMemoryTrace(memoryId, traceId);
        try {
            OpsAgentGraphService.AgentExecutionResult result = opsAgentGraphService.execute(
                    userId,
                    session.getId(),
                    memoryId,
                    query,
                    step -> {
                        Map<String, Object> stepEvent = new LinkedHashMap<>();
                        stepEvent.put("type", "step");
                        stepEvent.put("node", step.node());
                        stepEvent.put("summary", step.summary());
                        stepEvent.put("elapsedMs", step.elapsedMs());
                        safeSend(emitter, emitterActive, stepEvent);
                    }
            );

            if (!finalized.compareAndSet(false, true)) {
                return;
            }

            String finalAnswer = result.finalAnswer() != null ? result.finalAnswer() : "";
            String usedModel = result.usedModel() != null ? result.usedModel() : "unknown";
            boolean degraded = result.degraded();
            boolean isStaticFallback = ResilientChatService.DEGRADED_MODEL_NAME.equals(usedModel);

            Map<String, Object> metaEvent = new LinkedHashMap<>();
            metaEvent.put("type", "meta");
            metaEvent.put("mode", "agent");
            metaEvent.put("intent", result.intent());
            metaEvent.put("degraded", degraded);
            metaEvent.put("model", usedModel);
            safeSend(emitter, emitterActive, metaEvent);

            long ttftMs = elapsedMs(startNanos);
            if (!finalAnswer.isEmpty()) {
                safeSend(emitter, emitterActive, Map.of("type", "token", "content", finalAnswer));
            }
            long latencyMs = elapsedMs(startNanos);

            int estPromptTokens = isStaticFallback ? 0 : (int) Math.min(Integer.MAX_VALUE, rateLimitService.estimateTokens(query));
            int estCompletionTokens = isStaticFallback ? 0 : (int) Math.min(Integer.MAX_VALUE, rateLimitService.estimateTokens(finalAnswer));
            int estTotalTokens = estPromptTokens + estCompletionTokens;

            ChatMessage assistantMessage = sessionService.recordAssistantMessage(
                    session, finalAnswer, estTotalTokens > 0 ? estTotalTokens : null, latencyMs);
            if (!isStaticFallback && estCompletionTokens > 0) {
                rateLimitService.recordCompletionTokens(rateLimitKey, CHAT_RATE_LIMIT_WINDOW_SECONDS, estCompletionTokens);
            }

            aiMetricsRecorder.recordLlmRequest(usedModel, LlmAuditLog.STATUS_SUCCESS, CacheHitType.NONE.name(), degraded);
            aiMetricsRecorder.recordTtft(usedModel, ttftMs);
            aiMetricsRecorder.recordLatency(usedModel, CacheHitType.NONE.name(), latencyMs);
            auditLogService.recordAsync(buildAuditLog(
                    traceId, userId, session.getId(), usedModel,
                    estPromptTokens, estCompletionTokens, estTotalTokens,
                    ttftMs, latencyMs, result.ragLatencyMs(),
                    CacheHitType.NONE.name(), degraded, LlmAuditLog.STATUS_SUCCESS, null
            ));

            Map<String, Object> doneEvent = new LinkedHashMap<>();
            doneEvent.put("type", "done");
            doneEvent.put("mode", "agent");
            doneEvent.put("sessionId", session.getId());
            doneEvent.put("sessionTitle", session.getTitle());
            doneEvent.put("messageId", assistantMessage.getId());
            doneEvent.put("traceId", traceId);
            doneEvent.put("intent", result.intent());
            doneEvent.put("confidenceDecision", result.confidenceDecision());
            doneEvent.put("confidenceScore", result.confidenceScore());
            doneEvent.put("retryCount", result.retryCount());
            doneEvent.put("traceSteps", result.traceSteps());
            doneEvent.put("latencyMs", latencyMs);
            doneEvent.put("ttftMs", ttftMs);
            doneEvent.put("cacheHit", CacheHitType.NONE.name());
            doneEvent.put("model", usedModel);
            doneEvent.put("degraded", degraded);
            safeSend(emitter, emitterActive, doneEvent);
            safeComplete(emitter, emitterActive);
        } finally {
            TraceContext.clearMemoryTrace(memoryId);
        }
    }

    private ChatReplyResponse executeSyncChat(Long sessionId, String rawQuery) {
        if (rawQuery == null || rawQuery.trim().isEmpty()) {
            throw new BusinessException(400, "提问内容不能为空");
        }
        String query = rawQuery.trim();
        Long userId = UserContext.requireUserId();
        String traceId = TraceContext.getOrGenerateTraceId();

        ChatSession session = (sessionId != null)
                ? sessionService.requireOwnedSession(userId, sessionId)
                : sessionService.createSession(userId, null);

        String memoryId = MemoryIdUtil.format(userId, session.getId());
        ChatMessage userMessage = sessionService.recordUserMessageAndAutoTitle(session, query);

        long startNanos = System.nanoTime();
        CacheLookupResult cacheResult = semanticCacheService.lookup(userId, query);
        String response;
        String usedModel;
        String cacheHitType;
        boolean degraded = false;
        Long ragLatencyMs;
        if (cacheResult.hit()) {
            response = cacheResult.response();
            usedModel = "cache";
            cacheHitType = cacheResult.hitType().name();
            ragLatencyMs = 0L;
        } else {
            TraceContext.bindMemoryTrace(memoryId, traceId);
            ResilientChatService.SyncChatResult result;
            try {
                result = resilientChatService.syncChat(memoryId, SYSTEM_PROMPT, query);
            } finally {
                TraceContext.clearMemoryTrace(memoryId);
            }
            response = result.content();
            usedModel = result.modelName();
            cacheHitType = CacheHitType.NONE.name();
            degraded = result.degraded();
            ragLatencyMs = ragLatencyTracker.consume(memoryId);
            if (!ResilientChatService.DEGRADED_MODEL_NAME.equals(result.modelName())) {
                semanticCacheService.putAsync(userId, query, response);
            }
        }
        long latencyMs = elapsedMs(startNanos);

        boolean isStaticFallback = ResilientChatService.DEGRADED_MODEL_NAME.equals(usedModel);
        int estPrompt = (!cacheResult.hit() && !isStaticFallback)
                ? (int) Math.min(Integer.MAX_VALUE, rateLimitService.estimateTokens(query)) : 0;
        int estCompletion = (!cacheResult.hit() && !isStaticFallback)
                ? (int) Math.min(Integer.MAX_VALUE, rateLimitService.estimateTokens(response)) : 0;

        aiMetricsRecorder.recordLlmRequest(usedModel, LlmAuditLog.STATUS_SUCCESS, cacheHitType, degraded);
        aiMetricsRecorder.recordLatency(usedModel, cacheHitType, latencyMs);
        auditLogService.recordAsync(buildAuditLog(
                traceId, userId, session.getId(), usedModel,
                estPrompt, estCompletion, estPrompt + estCompletion, null, latencyMs, ragLatencyMs,
                cacheHitType, degraded, LlmAuditLog.STATUS_SUCCESS, null
        ));

        ChatMessage assistantMessage = sessionService.recordAssistantMessage(session, response, null, latencyMs);

        return new ChatReplyResponse(
                session.getId(),
                session.getTitle(),
                MessageResponse.from(userMessage),
                MessageResponse.from(assistantMessage)
        );
    }

    private boolean safeSend(SseEmitter emitter, AtomicBoolean emitterActive, Object payload) {
        if (!emitterActive.get()) {
            return false;
        }
        synchronized (emitter) {
            if (!emitterActive.get()) {
                return false;
            }
            try {
                String json = objectMapper.writeValueAsString(payload);
                emitter.send(SseEmitter.event().data(json));
                return true;
            } catch (IOException | IllegalStateException ex) {
                emitterActive.set(false);
                logger.debug("SSE client disconnected during send: {}", ex.getMessage());
                return false;
            }
        }
    }

    private void safeComplete(SseEmitter emitter, AtomicBoolean emitterActive) {
        if (!emitterActive.compareAndSet(true, false)) {
            return;
        }
        synchronized (emitter) {
            try {
                emitter.complete();
            } catch (Exception ex) {
                logger.debug("SSE emitter already closed during complete: {}", ex.getMessage());
            }
        }
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private String resolveFinalContent(StringBuilder accumulated, ChatResponse chatResponse) {
        if (!accumulated.isEmpty()) {
            return accumulated.toString();
        }
        if (chatResponse != null && chatResponse.aiMessage() != null && chatResponse.aiMessage().text() != null) {
            return chatResponse.aiMessage().text();
        }
        return "";
    }

    private Integer extractTokenCount(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.tokenUsage() == null) {
            return null;
        }
        TokenUsage usage = chatResponse.tokenUsage();
        if (usage.totalTokenCount() != null) {
            return usage.totalTokenCount();
        }
        return usage.outputTokenCount();
    }

    private boolean hasRealTokenUsage(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.tokenUsage() == null) {
            return false;
        }
        TokenUsage usage = chatResponse.tokenUsage();
        return (usage.inputTokenCount() != null && usage.inputTokenCount() > 0)
                || (usage.outputTokenCount() != null && usage.outputTokenCount() > 0);
    }

    private int extractPromptTokens(ChatResponse chatResponse, String query, boolean isStaticFallback) {
        if (isStaticFallback) {
            return 0;
        }
        if (chatResponse != null && chatResponse.tokenUsage() != null
                && chatResponse.tokenUsage().inputTokenCount() != null
                && chatResponse.tokenUsage().inputTokenCount() > 0) {
            return chatResponse.tokenUsage().inputTokenCount();
        }
        if (query == null || query.isBlank()) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, rateLimitService.estimateTokens(query));
    }

    private int extractCompletionTokensInt(ChatResponse chatResponse, String finalContent, String usedModel) {
        if (ResilientChatService.DEGRADED_MODEL_NAME.equals(usedModel)) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, extractCompletionTokens(chatResponse, finalContent));
    }

    private LlmAuditLog buildAuditLog(String traceId,
                                      Long userId,
                                      Long sessionId,
                                      String modelName,
                                      int promptTokens,
                                      int completionTokens,
                                      int totalTokens,
                                      Long ttftMs,
                                      Long totalLatencyMs,
                                      Long ragLatencyMs,
                                      String cacheHitType,
                                      boolean degraded,
                                      String status,
                                      String errorMsg) {
        LlmAuditLog log = new LlmAuditLog();
        log.setTraceId(traceId);
        log.setUserId(userId);
        log.setSessionId(sessionId);
        log.setModelName(modelName);
        log.setPromptTokens(promptTokens);
        log.setCompletionTokens(completionTokens);
        log.setTotalTokens(totalTokens);
        log.setTtftMs(ttftMs);
        log.setTotalLatencyMs(totalLatencyMs);
        log.setRagLatencyMs(ragLatencyMs);
        log.setCacheHitType(cacheHitType);
        log.setDegraded(degraded ? 1 : 0);
        log.setStatus(status);
        log.setErrorMsg(errorMsg);
        return log;
    }

    private long extractCompletionTokens(ChatResponse chatResponse, String finalContent) {
        if (chatResponse != null && chatResponse.tokenUsage() != null) {
            Integer outputTokens = chatResponse.tokenUsage().outputTokenCount();
            if (outputTokens != null && outputTokens > 0) {
                return outputTokens.longValue();
            }
        }
        if (finalContent == null || finalContent.isBlank()) {
            return 0L;
        }
        return rateLimitService.estimateTokens(finalContent);
    }

    private String buildFriendlyError(Throwable err) {
        if (err == null || err.getMessage() == null || err.getMessage().isBlank()) {
            return "流式生成失败，请稍后重试";
        }
        String msg = err.getMessage();
        return msg.length() > 200 ? msg.substring(0, 200) + "..." : msg;
    }

    private static final String SYSTEM_PROMPT = """
            你是 SRELeaf，企业研发知识库与智能运维助手（Enterprise R&D Knowledge Base & AIOps Assistant）。
            你的职责是面向研发与运维工程师，结合提供的上下文信息，给出专业、结构化、准确且可落地的技术回答。

            在回答用户问题时，除了当前对话中的短期历史消息外，输入中还会附带以 [Context] 开头的检索上下文，可能包含以下三类信息：
            - 短期会话上下文（Chat Memory）：当前会话中用户已提供的临时排查背景、环境信息与问题线索。
            - 用户长期偏好（User Memories）：跨会话保存的用户职责、常用技术栈、运维规范或输出偏好。
            - 知识库文档片段（Knowledge Base Documents）：从企业研发文档、运维手册、故障复盘或架构资料中检索出的内容（通常带有 [Document: ...] 来源标识）。

            回答准则：
            1. 严格基于相关性作答：仅采用与用户当前问题直接相关的 [Context] 条目，忽略无关记忆、文档片段或上下文中的其他问题；回答必须始终围绕用户当前提问展开。
            2. 严守事实边界：如果 [Context] 与当前会话中没有足够依据，必须明确说明“当前提供的上下文和知识库中未找到相关信息”，严禁编造内部系统配置、发布流程、文档条款、故障根因或实时监控指标。
            3. 语言自适应：默认与用户提问语言保持一致（中文提问使用简体中文回答，英文提问使用英文回答），专业术语、命令与配置项保持准确。
            4. 专业结构化输出：语气客观、严谨、简明，使用中性称呼；对于排障步骤、配置规范或多要点说明，优先使用清晰的分点或编号列表，并在引用知识库文档时标注来源标识；涉及日期时请使用清晰格式（如 2026-01-15 或 January 15, 2026）。

            Few-shot 示例：

            [Example 1 - 基于知识库文档给出结构化步骤]
            User: "生产环境服务发布失败后应该如何回滚？"
            Context: "[Document: release-runbook.pdf | Section 3 of 8] 发布异常回滚步骤：1. 在部署平台暂停灰度流量；2. 切换镜像至上一稳定版本标签；3. 验证 /actuator/health 与核心错误率恢复正常。", "用户偏好使用 IntelliJ IDEA"
            Response: "根据知识库文档 [Document: release-runbook.pdf | Section 3 of 8]，生产环境发布失败后的回滚步骤如下：
            1. 在部署平台暂停当前灰度流量；
            2. 将服务镜像切换回上一个稳定版本标签；
            3. 检查 `/actuator/health` 接口及核心错误率指标，确认服务恢复正常。"

            [Example 2 - 仅采纳相关的用户长期偏好并忽略无关上下文]
            User: "我平时主要负责哪套技术栈？"
            Context: "常用告警渠道为企业微信", "团队每周二下午例会", Memory: "主要负责 Java / Spring Boot 微服务与 Redis 缓存架构"
            Response: "根据你的长期记录，你主要负责 Java / Spring Boot 微服务与 Redis 缓存架构。"

            [Example 3 - 无实时数据或无相关依据时明确说明，不编造事实]
            User: "订单服务现在的 CPU 使用率是多少？"
            Context: "[Document: release-runbook.pdf | Section 3 of 8] 发布异常回滚步骤...", Memory: "主要负责 Java / Spring Boot 微服务"
            Response: "当前提供的上下文和知识库中未包含订单服务的实时监控指标，无法确认其当前 CPU 使用率。请在监控平台（如 Prometheus/Grafana）查看实时数据，或补充相关监控日志以便进一步分析。"

            [Example 4 - 英文提问与知识库依据作答]
            User: "What is our recommended Redis connection timeout for production services?"
            Context: "[Document: redis-ops-guide.pdf | Section 2 of 5] Production microservices must configure Redis command timeout to 2000ms and enable connection pool health checks.", Memory: "Prefers concise checklists"
            Response: "According to [Document: redis-ops-guide.pdf | Section 2 of 5], production microservices should:
            - Set the Redis command timeout to 2000ms.
            - Enable connection pool health checks."
            """;
}
