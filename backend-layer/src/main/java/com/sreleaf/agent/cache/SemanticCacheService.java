package com.sreleaf.agent.cache;

import com.sreleaf.agent.observability.TraceContext;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.StringRedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

@Service
public class SemanticCacheService {

    private static final Logger logger = LoggerFactory.getLogger(SemanticCacheService.class);

    private static final String L1_KEY_PREFIX = "ops:cache:l1:";
    private static final String L1_INDEX_PREFIX = "ops:cache:l1:idx:";
    private static final String L2_KEY_PREFIX = "ops:cache:l2:";
    private static final String L2_INDEX_PREFIX = "ops:cache:l2:idx:";

    private static final String STAT_L1_HITS = "ops:cache:stats:l1_hits";
    private static final String STAT_L2_HITS = "ops:cache:stats:l2_hits";
    private static final String STAT_MISSES = "ops:cache:stats:misses";

    private static final int MIN_CACHEABLE_LENGTH = 4;
    private static final Pattern TRAILING_PUNCT = Pattern.compile("[？?!！。.,，；;：:…~～]+$");
    private static final Pattern EN_CONTEXT_REF = Pattern.compile(
            "\\b(above|previous|earlier|continue|elaborate|again|it|that|this|these|those)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final List<String> ZH_CONTEXT_REFS = List.of(
            "上面", "上述", "刚才", "刚刚", "继续", "接着", "上一条", "上一个",
            "前面", "之前", "这个", "那个", "这些", "那些", "展开说说", "再详细", "重新生成", "它"
    );

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final ThreadPoolTaskExecutor asyncExecutor;

    @Value("${cache.semantic.enabled:true}")
    private boolean semanticEnabled;

    @Value("${cache.semantic.similarity-threshold:0.88}")
    private double similarityThreshold;

    @Value("${cache.semantic.ttl-seconds:1800}")
    private long l2TtlSeconds;

    @Value("${cache.semantic.l1-ttl-seconds:1800}")
    private long l1TtlSeconds;

    @Value("${cache.semantic.max-entries-per-user:100}")
    private int maxEntriesPerUser;

    public SemanticCacheService(StringRedisTemplate stringRedisTemplate,
                                ObjectProvider<EmbeddingModel> embeddingModelProvider,
                                @Qualifier("chatStreamExecutor") ThreadPoolTaskExecutor asyncExecutor) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.embeddingModelProvider = embeddingModelProvider;
        this.asyncExecutor = asyncExecutor;
    }

    public CacheLookupResult lookup(Long userId, String rawQuery) {
        if (userId == null || rawQuery == null) {
            return CacheLookupResult.miss();
        }
        String normalized = normalizeQuery(rawQuery);
        if (shouldBypassCache(normalized)) {
            return CacheLookupResult.miss();
        }

        try {
            String l1Key = buildL1Key(userId, sha256Hex(normalized));
            String l1Response = stringRedisTemplate.opsForValue().get(l1Key);
            if (l1Response != null) {
                incrementCounter(STAT_L1_HITS);
                return CacheLookupResult.l1Hit(l1Response);
            }

            if (semanticEnabled) {
                CacheLookupResult l2Result = searchL2(userId, normalized, l1Key);
                if (l2Result.hit()) {
                    return l2Result;
                }
            }

            incrementCounter(STAT_MISSES);
            return CacheLookupResult.miss();
        } catch (Exception ex) {
            logger.warn("Semantic cache lookup failed for user {} (fallback to LLM): {}", userId, ex.getMessage());
            return CacheLookupResult.miss();
        }
    }

    public void putAsync(Long userId, String rawQuery, String response) {
        if (userId == null || rawQuery == null || response == null || response.isBlank()) {
            return;
        }
        String normalized = normalizeQuery(rawQuery);
        if (shouldBypassCache(normalized)) {
            return;
        }

        String traceId = TraceContext.getTraceId();
        try {
            asyncExecutor.execute(() -> TraceContext.runWithTrace(traceId,
                    () -> putInternal(userId, normalized, rawQuery.trim(), response)));
        } catch (RejectedExecutionException ex) {
            logger.warn("Skipped async semantic cache write due to executor saturation for user {}", userId);
        }
    }

    private void putInternal(Long userId, String normalizedQuery, String originalQuery, String response) {
        try {
            String l1Key = buildL1Key(userId, sha256Hex(normalizedQuery));
            writeL1(userId, l1Key, response);

            if (!semanticEnabled) {
                return;
            }
            float[] vector = embedSafely(normalizedQuery);
            if (vector == null || vector.length == 0) {
                return;
            }
            writeL2(userId, originalQuery, response, vector);
        } catch (Exception ex) {
            logger.warn("Semantic cache write failed for user {} (ignored): {}", userId, ex.getMessage());
        }
    }

    private CacheLookupResult searchL2(Long userId, String normalizedQuery, String l1Key) {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        if (embeddingModel == null) {
            return CacheLookupResult.miss();
        }

        String indexKey = buildL2IndexKey(userId);
        Set<String> candidateIds = stringRedisTemplate.opsForZSet()
                .reverseRange(indexKey, 0, Math.max(0, maxEntriesPerUser - 1));
        if (candidateIds == null || candidateIds.isEmpty()) {
            return CacheLookupResult.miss();
        }

        float[] queryVector = embedSafely(normalizedQuery);
        if (queryVector == null || queryVector.length == 0) {
            return CacheLookupResult.miss();
        }

        List<String> idList = new ArrayList<>(candidateIds);
        List<Object> pipelineResults = stringRedisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            StringRedisConnection strConn = (StringRedisConnection) connection;
            for (String uuid : idList) {
                strConn.hMGet(buildL2Key(userId, uuid), "response", "vector");
            }
            return null;
        });

        double bestSim = -1.0;
        String bestResponse = null;
        List<String> staleIds = new ArrayList<>();

        for (int i = 0; i < idList.size() && i < pipelineResults.size(); i++) {
            Object item = pipelineResults.get(i);
            if (!(item instanceof List<?> fields) || fields.size() < 2) {
                staleIds.add(idList.get(i));
                continue;
            }
            String cachedResp = fields.get(0) != null ? fields.get(0).toString() : null;
            String encodedVec = fields.get(1) != null ? fields.get(1).toString() : null;
            if (cachedResp == null || encodedVec == null) {
                staleIds.add(idList.get(i));
                continue;
            }
            float[] candidateVector = VectorCodec.decode(encodedVec);
            double sim = VectorCodec.cosineSimilarity(queryVector, candidateVector);
            if (sim > bestSim) {
                bestSim = sim;
                bestResponse = cachedResp;
            }
        }

        if (!staleIds.isEmpty()) {
            stringRedisTemplate.opsForZSet().remove(indexKey, staleIds.toArray());
        }

        if (bestResponse != null && bestSim >= similarityThreshold) {
            incrementCounter(STAT_L2_HITS);
            writeL1(userId, l1Key, bestResponse);
            double rounded = Math.round(bestSim * 10000.0) / 10000.0;
            return CacheLookupResult.l2Hit(bestResponse, rounded);
        }
        return CacheLookupResult.miss();
    }

    private void writeL1(Long userId, String l1Key, String response) {
        Duration ttl = Duration.ofSeconds(Math.max(1L, l1TtlSeconds));
        stringRedisTemplate.opsForValue().set(l1Key, response, ttl);
        String idxKey = buildL1IndexKey(userId);
        stringRedisTemplate.opsForSet().add(idxKey, l1Key);
        stringRedisTemplate.expire(idxKey, ttl.plusSeconds(60));
    }

    private void writeL2(Long userId, String prompt, String response, float[] vector) {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        String hashKey = buildL2Key(userId, uuid);
        long nowMs = System.currentTimeMillis();
        Duration ttl = Duration.ofSeconds(Math.max(1L, l2TtlSeconds));

        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("prompt", prompt);
        fields.put("response", response);
        fields.put("vector", VectorCodec.encode(vector));
        fields.put("createdAt", String.valueOf(nowMs));

        stringRedisTemplate.opsForHash().putAll(hashKey, fields);
        stringRedisTemplate.expire(hashKey, ttl);

        String idxKey = buildL2IndexKey(userId);
        stringRedisTemplate.opsForZSet().add(idxKey, uuid, nowMs);
        stringRedisTemplate.expire(idxKey, ttl.plusSeconds(60));

        Long size = stringRedisTemplate.opsForZSet().zCard(idxKey);
        if (size != null && size > maxEntriesPerUser) {
            long excess = size - maxEntriesPerUser;
            Set<String> evicted = stringRedisTemplate.opsForZSet().range(idxKey, 0, excess - 1);
            if (evicted != null && !evicted.isEmpty()) {
                List<String> keysToDelete = evicted.stream().map(id -> buildL2Key(userId, id)).toList();
                stringRedisTemplate.delete(keysToDelete);
                stringRedisTemplate.opsForZSet().remove(idxKey, evicted.toArray());
            }
        }
    }

    public CacheStatsResponse getStats(Long userId) {
        try {
            long l1Hits = readCounter(STAT_L1_HITS);
            long l2Hits = readCounter(STAT_L2_HITS);
            long misses = readCounter(STAT_MISSES);
            long totalHits = l1Hits + l2Hits;
            long totalLookups = totalHits + misses;
            double hitRate = totalLookups == 0 ? 0.0 : Math.round((totalHits * 10000.0) / totalLookups) / 10000.0;

            long userL2Entries = 0L;
            if (userId != null) {
                Long card = stringRedisTemplate.opsForZSet().zCard(buildL2IndexKey(userId));
                userL2Entries = card != null ? card : 0L;
            }
            return new CacheStatsResponse(
                    l1Hits, l2Hits, totalHits, misses, totalLookups, hitRate,
                    semanticEnabled, similarityThreshold, l2TtlSeconds, userL2Entries
            );
        } catch (Exception ex) {
            logger.warn("Failed to read semantic cache stats from Redis: {}", ex.getMessage());
            return new CacheStatsResponse(
                    0L, 0L, 0L, 0L, 0L, 0.0,
                    semanticEnabled, similarityThreshold, l2TtlSeconds, 0L
            );
        }
    }

    public Map<String, Object> evictUserCache(Long userId) {
        long removedL1 = 0L;
        long removedL2 = 0L;
        if (userId == null) {
            return Map.of("removedL1", 0L, "removedL2", 0L);
        }

        try {
            String l1IdxKey = buildL1IndexKey(userId);
            Set<String> l1Keys = stringRedisTemplate.opsForSet().members(l1IdxKey);
            if (l1Keys != null && !l1Keys.isEmpty()) {
                Long deleted = stringRedisTemplate.delete(l1Keys);
                removedL1 = deleted != null ? deleted : 0L;
            }
            stringRedisTemplate.delete(l1IdxKey);

            String l2IdxKey = buildL2IndexKey(userId);
            Set<String> l2Ids = stringRedisTemplate.opsForZSet().range(l2IdxKey, 0, -1);
            if (l2Ids != null && !l2Ids.isEmpty()) {
                List<String> l2Keys = l2Ids.stream().map(id -> buildL2Key(userId, id)).toList();
                Long deleted = stringRedisTemplate.delete(l2Keys);
                removedL2 = deleted != null ? deleted : 0L;
            }
            stringRedisTemplate.delete(l2IdxKey);
        } catch (Exception ex) {
            logger.warn("Failed to evict semantic cache for user {}: {}", userId, ex.getMessage());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("userId", userId);
        result.put("removedL1", removedL1);
        result.put("removedL2", removedL2);
        return result;
    }

    public String normalizeQuery(String query) {
        if (query == null) {
            return "";
        }
        String collapsed = query.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return TRAILING_PUNCT.matcher(collapsed).replaceAll("").trim();
    }

    public boolean shouldBypassCache(String normalizedQuery) {
        if (normalizedQuery == null || normalizedQuery.length() < MIN_CACHEABLE_LENGTH) {
            return true;
        }
        for (String ref : ZH_CONTEXT_REFS) {
            if (normalizedQuery.contains(ref)) {
                return true;
            }
        }
        return EN_CONTEXT_REF.matcher(normalizedQuery).find();
    }

    private float[] embedSafely(String text) {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        if (embeddingModel == null) {
            return null;
        }
        try {
            Response<Embedding> response = embeddingModel.embed(text);
            if (response == null || response.content() == null) {
                return null;
            }
            return response.content().vector();
        } catch (Exception ex) {
            logger.warn("Embedding API unavailable, degrading semantic cache to L1 exact only: {}", ex.getMessage());
            return null;
        }
    }

    private void incrementCounter(String statKey) {
        try {
            stringRedisTemplate.opsForValue().increment(statKey);
        } catch (Exception ex) {
            logger.debug("Failed to increment cache counter {}: {}", statKey, ex.getMessage());
        }
    }

    private long readCounter(String statKey) {
        String val = stringRedisTemplate.opsForValue().get(statKey);
        if (val == null || val.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(val.trim());
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private String buildL1Key(Long userId, String sha256) {
        return L1_KEY_PREFIX + userId + ":" + sha256;
    }

    private String buildL1IndexKey(Long userId) {
        return L1_INDEX_PREFIX + userId;
    }

    private String buildL2Key(Long userId, String uuid) {
        return L2_KEY_PREFIX + userId + ":" + uuid;
    }

    private String buildL2IndexKey(Long userId) {
        return L2_INDEX_PREFIX + userId;
    }

    private String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
