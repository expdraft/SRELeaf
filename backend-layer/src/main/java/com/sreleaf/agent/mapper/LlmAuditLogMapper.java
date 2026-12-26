package com.sreleaf.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sreleaf.agent.entity.LlmAuditLog;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface LlmAuditLogMapper extends BaseMapper<LlmAuditLog> {

    @Select("""
            SELECT
                COUNT(*) AS totalRequests,
                COALESCE(SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END), 0) AS successRequests,
                COALESCE(SUM(CASE WHEN status = 'ERROR' THEN 1 ELSE 0 END), 0) AS errorRequests,
                COALESCE(SUM(CASE WHEN status = 'RATE_LIMITED' THEN 1 ELSE 0 END), 0) AS rateLimitedRequests,
                COALESCE(SUM(COALESCE(prompt_tokens, 0)), 0) AS totalPromptTokens,
                COALESCE(SUM(COALESCE(completion_tokens, 0)), 0) AS totalCompletionTokens,
                COALESCE(SUM(COALESCE(total_tokens, 0)), 0) AS totalTokens,
                COALESCE(AVG(ttft_ms), 0) AS avgTtftMs,
                COALESCE(AVG(total_latency_ms), 0) AS avgLatencyMs,
                COALESCE(SUM(CASE WHEN cache_hit_type = 'L1_EXACT' THEN 1 ELSE 0 END), 0) AS l1Hits,
                COALESCE(SUM(CASE WHEN cache_hit_type = 'L2_SEMANTIC' THEN 1 ELSE 0 END), 0) AS l2Hits,
                COALESCE(SUM(CASE WHEN degraded = 1 THEN 1 ELSE 0 END), 0) AS degradedCount
            FROM llm_audit_log
            WHERE user_id = #{userId}
            """)
    Map<String, Object> selectUserSummary(@Param("userId") Long userId);

    @Select("""
            SELECT
                COUNT(*) AS totalRequests,
                COALESCE(SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END), 0) AS successRequests,
                COALESCE(SUM(CASE WHEN status = 'ERROR' THEN 1 ELSE 0 END), 0) AS errorRequests,
                COALESCE(SUM(CASE WHEN status = 'RATE_LIMITED' THEN 1 ELSE 0 END), 0) AS rateLimitedRequests,
                COALESCE(SUM(COALESCE(total_tokens, 0)), 0) AS totalTokens,
                COALESCE(AVG(ttft_ms), 0) AS avgTtftMs,
                COALESCE(AVG(total_latency_ms), 0) AS avgLatencyMs,
                COALESCE(SUM(CASE WHEN cache_hit_type IN ('L1_EXACT', 'L2_SEMANTIC') THEN 1 ELSE 0 END), 0) AS cacheHits,
                COALESCE(SUM(CASE WHEN degraded = 1 THEN 1 ELSE 0 END), 0) AS degradedCount
            FROM llm_audit_log
            WHERE user_id = #{userId}
              AND created_at >= #{since}
            """)
    Map<String, Object> selectUserRecentSummary(@Param("userId") Long userId, @Param("since") LocalDateTime since);

    @Select("""
            SELECT id, trace_id, model_name, status, error_msg, total_latency_ms, created_at
            FROM llm_audit_log
            WHERE user_id = #{userId}
              AND created_at >= #{since}
              AND status <> 'SUCCESS'
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit}
            """)
    List<LlmAuditLog> selectRecentFailures(@Param("userId") Long userId,
                                           @Param("since") LocalDateTime since,
                                           @Param("limit") int limit);
}
