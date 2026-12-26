package com.sreleaf.agent.controller;

import com.sreleaf.agent.cache.CacheStatsResponse;
import com.sreleaf.agent.cache.SemanticCacheService;
import com.sreleaf.agent.common.Result;
import com.sreleaf.agent.security.UserContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/cache")
public class CacheAdminController {

    private final SemanticCacheService semanticCacheService;

    public CacheAdminController(SemanticCacheService semanticCacheService) {
        this.semanticCacheService = semanticCacheService;
    }

    @GetMapping("/stats")
    public Result<CacheStatsResponse> stats() {
        Long userId = UserContext.requireUserId();
        return Result.ok(semanticCacheService.getStats(userId));
    }

    @DeleteMapping
    public Result<Map<String, Object>> clearCurrentUserCache() {
        Long userId = UserContext.requireUserId();
        return Result.ok(semanticCacheService.evictUserCache(userId));
    }
}
