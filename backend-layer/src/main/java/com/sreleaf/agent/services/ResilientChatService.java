package com.sreleaf.agent.services;

import com.sreleaf.agent.observability.TraceContext;
import com.sreleaf.agent.security.UserContext;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Service
public class ResilientChatService {

    public static final String DEGRADED_MODEL_NAME = "degraded-fallback";
    private static final String GRACEFUL_FALLBACK_REPLY =
            "当前智能模型服务暂时不可用或响应超时，系统已自动触发容错降级。请稍后重试，或联系管理员检查模型服务状态。";

    private static final Logger logger = LoggerFactory.getLogger(ResilientChatService.class);

    private final BasicChatAssistant primaryAssistant;
    private final ObjectProvider<BasicChatAssistant> fallbackAssistantProvider;
    private final ChatModel primaryChatModel;
    private final ObjectProvider<ChatModel> fallbackChatModelProvider;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final RetryRegistry retryRegistry;
    private final ThreadPoolTaskExecutor streamExecutor;

    @Value("${langchain4j.open-ai.chat-model.model-name:gpt-4o-mini}")
    private String primaryModelName;

    @Value("${langchain4j.open-ai.streaming-chat-model.model-name:${langchain4j.open-ai.chat-model.model-name:gpt-4o-mini}}")
    private String primaryStreamingModelName;

    @Value("${llm.fallback.model-name:gpt-4o-mini}")
    private String fallbackModelName;

    public ResilientChatService(
            @Qualifier("primaryChatAssistant") BasicChatAssistant primaryAssistant,
            @Qualifier("fallbackChatAssistant") ObjectProvider<BasicChatAssistant> fallbackAssistantProvider,
            @Qualifier("primaryChatModel") ChatModel primaryChatModel,
            @Qualifier("fallbackChatModel") ObjectProvider<ChatModel> fallbackChatModelProvider,
            CircuitBreakerRegistry circuitBreakerRegistry,
            RetryRegistry retryRegistry,
            @Qualifier("chatStreamExecutor") ThreadPoolTaskExecutor streamExecutor) {
        this.primaryAssistant = primaryAssistant;
        this.fallbackAssistantProvider = fallbackAssistantProvider;
        this.primaryChatModel = primaryChatModel;
        this.fallbackChatModelProvider = fallbackChatModelProvider;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.retryRegistry = retryRegistry;
        this.streamExecutor = streamExecutor;
    }

    @FunctionalInterface
    public interface CompleteHandler {
        void onComplete(ChatResponse response, String modelName, boolean degraded);
    }

    public record StreamCallbacks(
            Consumer<Map<String, Object>> onMeta,
            Consumer<String> onToken,
            CompleteHandler onComplete,
            Consumer<Throwable> onError
    ) {
    }

    public record SyncChatResult(String content, String modelName, boolean degraded) {
    }

    public void streamChat(String memoryId, String systemPrompt, String query, StreamCallbacks callbacks) {
        CircuitBreaker primaryCb = circuitBreakerRegistry.circuitBreaker("primaryLlm");
        Retry primaryRetry = retryRegistry.retry("primaryLlm");
        int maxAttempts = Math.max(1, primaryRetry.getRetryConfig().getMaxAttempts());
        String traceId = TraceContext.getTraceId();
        Long userId = UserContext.getUserId();
        attemptPrimaryStream(1, maxAttempts, primaryCb, traceId, userId, memoryId, systemPrompt, query, callbacks);
    }

    private void attemptPrimaryStream(int attempt,
                                      int maxAttempts,
                                      CircuitBreaker primaryCb,
                                      String traceId,
                                      Long userId,
                                      String memoryId,
                                      String systemPrompt,
                                      String query,
                                      StreamCallbacks callbacks) {
        runWithContext(traceId, userId, () -> {
            if (!primaryCb.tryAcquirePermission()) {
                logger.warn("Primary LLM circuit breaker is {} (memoryId={}), degrading to fallback.",
                        primaryCb.getState(), memoryId);
                invokeFallbackOrGraceful(traceId, userId, memoryId, systemPrompt, query, callbacks, "PRIMARY_CIRCUIT_OPEN");
                return;
            }

            long startNanos = System.nanoTime();
            AtomicBoolean firstTokenEmitted = new AtomicBoolean(false);
            AtomicBoolean attemptClosed = new AtomicBoolean(false);

            try {
                primaryAssistant.chatStream(memoryId, systemPrompt, query)
                        .onPartialResponse(token -> {
                            if (token == null || token.isEmpty()) {
                                return;
                            }
                            if (firstTokenEmitted.compareAndSet(false, true)) {
                                emitMeta(callbacks, false, primaryStreamingModelName, null);
                            }
                            callbacks.onToken().accept(token);
                        })
                        .onCompleteResponse(chatResponse -> {
                            if (!attemptClosed.compareAndSet(false, true)) {
                                return;
                            }
                            primaryCb.onSuccess(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                            if (firstTokenEmitted.compareAndSet(false, true)) {
                                emitMeta(callbacks, false, primaryStreamingModelName, null);
                            }
                            callbacks.onComplete().onComplete(chatResponse, primaryStreamingModelName, false);
                        })
                        .onError(err -> handlePrimaryStreamFailure(
                                attempt, maxAttempts, primaryCb, startNanos,
                                firstTokenEmitted, attemptClosed,
                                traceId, userId, memoryId, systemPrompt, query, callbacks, err))
                        .start();
            } catch (Throwable syncErr) {
                handlePrimaryStreamFailure(
                        attempt, maxAttempts, primaryCb, startNanos,
                        firstTokenEmitted, attemptClosed,
                        traceId, userId, memoryId, systemPrompt, query, callbacks, syncErr);
            }
        });
    }

    private void handlePrimaryStreamFailure(int attempt,
                                            int maxAttempts,
                                            CircuitBreaker primaryCb,
                                            long startNanos,
                                            AtomicBoolean firstTokenEmitted,
                                            AtomicBoolean attemptClosed,
                                            String traceId,
                                            Long userId,
                                            String memoryId,
                                            String systemPrompt,
                                            String query,
                                            StreamCallbacks callbacks,
                                            Throwable err) {
        if (!attemptClosed.compareAndSet(false, true)) {
            return;
        }
        runWithContext(traceId, userId, () -> {
            primaryCb.onError(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS, err);

            if (firstTokenEmitted.get()) {
                logger.error("Primary LLM stream failed after first token (memoryId={}); skipping retry/fallback to avoid duplicate output.",
                        memoryId, err);
                callbacks.onError().accept(err);
                return;
            }

            if (attempt < maxAttempts && isTransientError(err)) {
                logger.warn("Primary LLM transient failure before first token (attempt {}/{}, memoryId={}): {}; scheduling retry.",
                        attempt, maxAttempts, memoryId, summarizeError(err));
                try {
                    streamExecutor.execute(() -> {
                        sleepQuietly(500L);
                        attemptPrimaryStream(attempt + 1, maxAttempts, primaryCb, traceId, userId, memoryId, systemPrompt, query, callbacks);
                    });
                    return;
                } catch (Exception rejected) {
                    logger.warn("Retry scheduling rejected for memoryId={}, proceeding directly to fallback.", memoryId);
                }
            }

            logger.warn("Primary LLM failed before first token (memoryId={}): {}; switching to fallback.",
                    memoryId, summarizeError(err));
            invokeFallbackOrGraceful(traceId, userId, memoryId, systemPrompt, query, callbacks, "PRIMARY_FAILED");
        });
    }

    private void invokeFallbackOrGraceful(String traceId,
                                          Long userId,
                                          String memoryId,
                                          String systemPrompt,
                                          String query,
                                          StreamCallbacks callbacks,
                                          String reason) {
        runWithContext(traceId, userId, () -> {
            BasicChatAssistant fallbackAssistant = fallbackAssistantProvider.getIfAvailable();
            if (fallbackAssistant == null) {
                logger.warn("Fallback LLM is not enabled (memoryId={}, reason={}); returning graceful degraded response.",
                        memoryId, reason);
                emitGracefulFallback(callbacks, reason);
                return;
            }

            logger.warn("Switching stream chat to fallback model '{}' (memoryId={}, reason={}).",
                    fallbackModelName, memoryId, reason);
            AtomicBoolean fallbackFirstToken = new AtomicBoolean(false);
            AtomicBoolean fallbackClosed = new AtomicBoolean(false);
            emitMeta(callbacks, true, fallbackModelName, reason);

            try {
                fallbackAssistant.chatStream(memoryId, systemPrompt, query)
                        .onPartialResponse(token -> {
                            if (token == null || token.isEmpty()) {
                                return;
                            }
                            fallbackFirstToken.set(true);
                            callbacks.onToken().accept(token);
                        })
                        .onCompleteResponse(resp -> {
                            if (fallbackClosed.compareAndSet(false, true)) {
                                callbacks.onComplete().onComplete(resp, fallbackModelName, true);
                            }
                        })
                        .onError(err -> {
                            if (!fallbackClosed.compareAndSet(false, true)) {
                                return;
                            }
                            runWithContext(traceId, userId, () -> {
                                logger.error("Fallback LLM '{}' failed (memoryId={}): {}",
                                        fallbackModelName, memoryId, summarizeError(err));
                                if (fallbackFirstToken.get()) {
                                    callbacks.onError().accept(err);
                                } else {
                                    emitGracefulFallback(callbacks, "FALLBACK_FAILED");
                                }
                            });
                        })
                        .start();
            } catch (Throwable syncErr) {
                if (fallbackClosed.compareAndSet(false, true)) {
                    logger.error("Fallback LLM '{}' failed synchronously (memoryId={}): {}",
                            fallbackModelName, memoryId, summarizeError(syncErr));
                    emitGracefulFallback(callbacks, "FALLBACK_FAILED");
                }
            }
        });
    }

    private void runWithContext(String traceId, Long userId, Runnable action) {
        Long previousUserId = UserContext.getUserId();
        if (userId != null) {
            UserContext.setUserId(userId);
        }
        try {
            TraceContext.runWithTrace(traceId, action);
        } finally {
            if (previousUserId != null) {
                UserContext.setUserId(previousUserId);
            } else {
                UserContext.clear();
            }
        }
    }

    private void emitGracefulFallback(StreamCallbacks callbacks, String reason) {
        emitMeta(callbacks, true, DEGRADED_MODEL_NAME, reason);
        callbacks.onToken().accept(GRACEFUL_FALLBACK_REPLY);
        callbacks.onComplete().onComplete(null, DEGRADED_MODEL_NAME, true);
    }

    public SyncChatResult syncChat(String memoryId, String systemPrompt, String query) {
        CircuitBreaker primaryCb = circuitBreakerRegistry.circuitBreaker("primaryLlm");
        Retry primaryRetry = retryRegistry.retry("primaryLlm");
        int maxAttempts = Math.max(1, primaryRetry.getRetryConfig().getMaxAttempts());

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (!primaryCb.tryAcquirePermission()) {
                logger.warn("Primary LLM circuit breaker is {} during syncChat (memoryId={}), using fallback.",
                        primaryCb.getState(), memoryId);
                break;
            }
            long startNanos = System.nanoTime();
            try {
                String answer = primaryAssistant.chat(memoryId, systemPrompt, query);
                primaryCb.onSuccess(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                return new SyncChatResult(answer, primaryModelName, false);
            } catch (Throwable err) {
                primaryCb.onError(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS, err);
                if (attempt < maxAttempts && isTransientError(err)) {
                    logger.warn("Primary syncChat transient error (attempt {}/{}): {}", attempt, maxAttempts, summarizeError(err));
                    sleepQuietly(500L);
                    continue;
                }
                logger.warn("Primary syncChat failed (memoryId={}): {}; switching to fallback.", memoryId, summarizeError(err));
                break;
            }
        }

        BasicChatAssistant fallbackAssistant = fallbackAssistantProvider.getIfAvailable();
        if (fallbackAssistant != null) {
            try {
                String fallbackAnswer = fallbackAssistant.chat(memoryId, systemPrompt, query);
                return new SyncChatResult(fallbackAnswer, fallbackModelName, true);
            } catch (Throwable err) {
                logger.error("Fallback syncChat failed (memoryId={}): {}", memoryId, summarizeError(err));
            }
        }
        return new SyncChatResult(GRACEFUL_FALLBACK_REPLY, DEGRADED_MODEL_NAME, true);
    }

    public SyncChatResult syncModelCall(String systemPrompt, String userPrompt) {
        List<ChatMessage> messages = (systemPrompt != null && !systemPrompt.isBlank())
                ? List.of(SystemMessage.from(systemPrompt), UserMessage.from(userPrompt))
                : List.of(UserMessage.from(userPrompt));
        CircuitBreaker primaryCb = circuitBreakerRegistry.circuitBreaker("primaryLlm");
        Retry primaryRetry = retryRegistry.retry("primaryLlm");
        int maxAttempts = Math.max(1, primaryRetry.getRetryConfig().getMaxAttempts());

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (!primaryCb.tryAcquirePermission()) {
                logger.warn("Primary LLM circuit breaker is {} during syncModelCall, using fallback.", primaryCb.getState());
                break;
            }
            long startNanos = System.nanoTime();
            try {
                ChatResponse resp = primaryChatModel.chat(messages);
                primaryCb.onSuccess(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                String text = (resp != null && resp.aiMessage() != null && resp.aiMessage().text() != null)
                        ? resp.aiMessage().text() : "";
                return new SyncChatResult(text, primaryModelName, false);
            } catch (Throwable err) {
                primaryCb.onError(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS, err);
                if (attempt < maxAttempts && isTransientError(err)) {
                    logger.warn("Primary syncModelCall transient error (attempt {}/{}): {}", attempt, maxAttempts, summarizeError(err));
                    sleepQuietly(500L);
                    continue;
                }
                logger.warn("Primary syncModelCall failed: {}; switching to fallback.", summarizeError(err));
                break;
            }
        }

        ChatModel fallbackModel = fallbackChatModelProvider.getIfAvailable();
        if (fallbackModel != null) {
            try {
                ChatResponse resp = fallbackModel.chat(messages);
                String text = (resp != null && resp.aiMessage() != null && resp.aiMessage().text() != null)
                        ? resp.aiMessage().text() : "";
                return new SyncChatResult(text, fallbackModelName, true);
            } catch (Throwable err) {
                logger.error("Fallback syncModelCall failed: {}", summarizeError(err));
            }
        }
        return new SyncChatResult(GRACEFUL_FALLBACK_REPLY, DEGRADED_MODEL_NAME, true);
    }

    private void emitMeta(StreamCallbacks callbacks, boolean degraded, String model, String reason) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("type", "meta");
        meta.put("degraded", degraded);
        meta.put("model", model);
        if (reason != null && !reason.isBlank()) {
            meta.put("reason", reason);
        }
        callbacks.onMeta().accept(meta);
    }

    private boolean isTransientError(Throwable err) {
        Throwable cursor = err;
        while (cursor != null) {
            if (cursor instanceof TimeoutException
                    || cursor instanceof HttpTimeoutException
                    || cursor instanceof SocketTimeoutException
                    || cursor instanceof ConnectException
                    || cursor instanceof IOException) {
                return true;
            }
            String msg = cursor.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("429")
                        || lower.contains("rate limit")
                        || lower.contains("too many requests")
                        || lower.contains("timeout")
                        || lower.contains("timed out")
                        || lower.contains("502")
                        || lower.contains("503")
                        || lower.contains("504")
                        || lower.contains("connection reset")) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private String summarizeError(Throwable err) {
        if (err == null) {
            return "unknown";
        }
        return err.getClass().getSimpleName() + (err.getMessage() != null ? ": " + err.getMessage() : "");
    }
}
