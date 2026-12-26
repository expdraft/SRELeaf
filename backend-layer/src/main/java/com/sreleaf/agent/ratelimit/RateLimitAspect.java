package com.sreleaf.agent.ratelimit;

import com.sreleaf.agent.cache.CacheHitType;
import com.sreleaf.agent.dto.ChatRequest;
import com.sreleaf.agent.dto.ChatStreamRequest;
import com.sreleaf.agent.entity.LlmAuditLog;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.observability.TraceContext;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.services.AuditLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Aspect
@Component
public class RateLimitAspect {

    private static final Logger logger = LoggerFactory.getLogger(RateLimitAspect.class);

    private final RateLimitService rateLimitService;
    private final AiMetricsRecorder aiMetricsRecorder;
    private final AuditLogService auditLogService;

    public RateLimitAspect(RateLimitService rateLimitService,
                           AiMetricsRecorder aiMetricsRecorder,
                           AuditLogService auditLogService) {
        this.rateLimitService = rateLimitService;
        this.aiMetricsRecorder = aiMetricsRecorder;
        this.auditLogService = auditLogService;
    }

    @Around("@annotation(rateLimit)")
    public Object around(ProceedingJoinPoint joinPoint, RateLimit rateLimit) throws Throwable {
        Long userId = UserContext.getUserId();
        RateLimitDecision decision = RateLimitDecision.failOpen();
        try {
            HttpServletRequest request = currentHttpRequest();
            String key = rateLimitService.resolveRateLimitKey(rateLimit.keyPrefix(), userId, request);
            String query = extractQuery(joinPoint.getArgs());
            long estimatedTokens = rateLimitService.estimateTokens(query);

            decision = rateLimitService.checkAndPreDeduct(
                    key,
                    rateLimit.rpm(),
                    rateLimit.tpm(),
                    rateLimit.windowSeconds(),
                    estimatedTokens
            );
        } catch (Exception ex) {
            logger.warn("RateLimitAspect encountered unexpected error, allowing request (fail-open): {}", ex.getMessage());
            decision = RateLimitDecision.failOpen();
        }

        if (!decision.allowed()) {
            aiMetricsRecorder.recordRateLimitRejected(decision.dimension());
            aiMetricsRecorder.recordLlmRequest("rate-limited", LlmAuditLog.STATUS_RATE_LIMITED, CacheHitType.NONE.name(), false);
            recordRateLimitedAudit(userId, extractSessionId(joinPoint.getArgs()), decision);
            throw new RateLimitExceededException(
                    decision.dimension(),
                    decision.retryAfterMs(),
                    decision.currentRpm(),
                    decision.currentTpm()
            );
        }

        return joinPoint.proceed();
    }

    private void recordRateLimitedAudit(Long userId, Long sessionId, RateLimitDecision decision) {
        LlmAuditLog log = new LlmAuditLog();
        log.setTraceId(TraceContext.getOrGenerateTraceId());
        log.setUserId(userId);
        log.setSessionId(sessionId);
        log.setModelName("rate-limited");
        log.setCacheHitType(CacheHitType.NONE.name());
        log.setDegraded(0);
        log.setStatus(LlmAuditLog.STATUS_RATE_LIMITED);
        log.setErrorMsg("Rate limit exceeded: dimension=" + decision.dimension() + ", retryAfterMs=" + decision.retryAfterMs());
        auditLogService.recordAsync(log);
    }

    private Long extractSessionId(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg instanceof ChatStreamRequest streamReq) {
                return streamReq.sessionId();
            }
        }
        return null;
    }

    private HttpServletRequest currentHttpRequest() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            return servletAttrs.getRequest();
        }
        return null;
    }

    private String extractQuery(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg instanceof ChatStreamRequest streamReq) {
                return streamReq.query();
            }
            if (arg instanceof ChatRequest chatReq) {
                return chatReq.query();
            }
        }
        return null;
    }
}
