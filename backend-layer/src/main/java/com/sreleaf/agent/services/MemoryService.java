package com.sreleaf.agent.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

@Service
public class MemoryService {

    private final Logger logger = LoggerFactory.getLogger(MemoryService.class);

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private HttpClient httpClient;

    @Autowired
    private LocalKnowledgeFallbackStore localKnowledgeFallbackStore;

    @Value("${agent.memory.server.url}")
    private String agentMemoryServerUrl;

    @Retry(name = "memoryService", fallbackMethod = "searchUserMemoriesFallback")
    @CircuitBreaker(name = "memoryService")
    public List<String> searchUserMemories(String userId, String memory) {
        var searchRequest = Map.of(
                "user_id", Map.of("eq", userId),
                "namespace", Map.of("any",
                        List.of(SHORT_TERM_MEMORY_NAMESPACE,
                                LONG_TERM_MEMORY_NAMESPACE)),
                "text", memory,
                "limit", 5
        );

        return extractTexts(executeSearch(searchRequest));
    }

    private List<String> searchUserMemoriesFallback(String userId, String memory, Throwable ex) {
        logger.warn("MemoryService.searchUserMemories degraded for user {} (fallback to empty list): {}",
                userId, ex.getMessage());
        return List.of();
    }

    public boolean createUserMemory(String sessionId, String userId,
                                    String timezone, String memory) {
        var memoryData = Map.of(
                "memories", List.of(Map.of(
                        "id", sessionId,
                        "session_id", sessionId,
                        "user_id", userId,
                        "namespace", LONG_TERM_MEMORY_NAMESPACE,
                        "text", memory,
                        "memory_type", MEMORY_TYPE_SEMANTIC
                ))
        );

        try {
            var request = buildJsonRequest(
                    URI.create(agentMemoryServerUrl + "/v1/long-term-memory/"),
                    memoryData,
                    "POST"
            );

            var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == HttpStatus.OK.value()) {
                var root = objectMapper.readTree(response.body());
                return "ok".equals(root.path("status").asText());
            }
        } catch (Exception ex) {
            logger.error("Error saving long-term memory", ex);
        }

        return false;
    }

    public void createKnowledgeBaseEntry(String memory) {
        try {
            storeKnowledgeBaseChunk(null, null, 0, memory);
        } catch (Exception ex) {
            logger.error("Exception occurred while creating long-term memory", ex);
        }
    }

    public void storeKnowledgeBaseChunk(Long docId, Long userId, int sectionIndex, String memory) {
        var sanitizedMemory = Optional.ofNullable(memory)
                .map(m -> m.replaceAll("[\\r\\n]+", " "))
                .map(m -> m.replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", ""))
                .orElse("");

        String entryId = (docId != null && sectionIndex > 0)
                ? "kb.doc.%d.chunk.%d".formatted(docId, sectionIndex)
                : "knowledge.entry.%s".formatted(UUID.randomUUID());

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", entryId);
        item.put("namespace", KNOWLEDGE_NAMESPACE);
        item.put("text", sanitizedMemory);
        item.put("memory_type", MEMORY_TYPE_SEMANTIC);
        if (userId != null) {
            item.put("user_id", String.valueOf(userId));
        }

        var memoryData = Map.of("memories", List.of(item));

        try {
            var request = buildJsonRequest(
                    URI.create(agentMemoryServerUrl + "/v1/long-term-memory/"),
                    memoryData,
                    "POST",
                    INGEST_REQUEST_TIMEOUT
            );

            var response = sendWithTransientRetry(request, 3);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String body = response.body() != null ? response.body() : "";
                if (body.length() > 200) {
                    body = body.substring(0, 200) + "...";
                }
                throw new IllegalStateException("Memory server returned HTTP " + response.statusCode()
                        + (body.isBlank() ? "" : ": " + body));
            }
            if (docId != null) {
                if (sectionIndex == 1) {
                    localKnowledgeFallbackStore.removeDoc(docId);
                }
                localKnowledgeFallbackStore.registerChunk(docId, sanitizedMemory);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Knowledge chunk ingestion interrupted", ex);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Knowledge chunk ingestion failed: " + ex.getClass().getSimpleName()
                    + (ex.getMessage() != null ? " - " + ex.getMessage() : ""), ex);
        }
    }

    HttpResponse<String> sendWithTransientRetry(HttpRequest request, int maxAttempts)
            throws java.io.IOException, InterruptedException {
        java.io.IOException lastIo = null;
        int attempts = Math.max(1, maxAttempts);
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (java.io.IOException ex) {
                lastIo = ex;
                if (attempt >= attempts) {
                    throw ex;
                }
                logger.warn("Transient IO error calling agent-memory-server (attempt {}/{}): {}",
                        attempt, attempts, ex.getMessage());
                Thread.sleep(150L * attempt);
            }
        }
        throw lastIo;
    }

    public int deleteKnowledgeBaseChunks(Long docId, int chunkCount) {
        localKnowledgeFallbackStore.removeDoc(docId);
        if (docId == null || chunkCount <= 0) {
            return 0;
        }
        int deleted = 0;
        int batchSize = 50;
        for (int start = 1; start <= chunkCount; start += batchSize) {
            int end = Math.min(chunkCount, start + batchSize - 1);
            StringBuilder query = new StringBuilder();
            for (int i = start; i <= end; i++) {
                if (query.length() > 0) {
                    query.append('&');
                }
                query.append("memory_ids=").append("kb.doc.").append(docId).append(".chunk.").append(i);
            }
            try {
                var request = buildJsonRequest(
                        URI.create(agentMemoryServerUrl + "/v1/long-term-memory?" + query),
                        null,
                        "DELETE",
                        REQUEST_TIMEOUT
                );
                var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    deleted += (end - start + 1);
                } else {
                    logger.warn("Memory server chunk cleanup for docId={} (chunks {}-{}) returned HTTP {} (local deletion will proceed)",
                            docId, start, end, response.statusCode());
                    break;
                }
            } catch (Exception ex) {
                logger.warn("Memory server chunk cleanup skipped for docId={} ({}): {}",
                        docId, ex.getClass().getSimpleName(), ex.getMessage());
                break;
            }
        }
        if (deleted > 0) {
            logger.info("Deleted {} knowledge base chunks from memory server for docId={}", deleted, docId);
        }
        return deleted;
    }

    @Retry(name = "memoryService", fallbackMethod = "searchKnowledgeBaseFallback")
    @CircuitBreaker(name = "memoryService")
    public List<String> searchKnowledgeBase(String memory) {
        var searchRequest = Map.of(
                "namespace", Map.of("eq", KNOWLEDGE_NAMESPACE),
                "text", memory,
                "limit", 5
        );

        return extractTexts(executeSearch(searchRequest));
    }

    private List<String> searchKnowledgeBaseFallback(String memory, Throwable ex) {
        List<String> localHits = localKnowledgeFallbackStore.search(memory, 5);
        if (!localHits.isEmpty()) {
            logger.warn("MemoryService.searchKnowledgeBase degraded (using {} local KB fallback chunks): {}",
                    localHits.size(), ex.getMessage());
            return localHits;
        }
        logger.warn("MemoryService.searchKnowledgeBase degraded (fallback to empty list): {}", ex.getMessage());
        return List.of();
    }

    private HttpRequest buildJsonRequest(URI uri, Object body, String method) {
        return buildJsonRequest(uri, body, method, REQUEST_TIMEOUT);
    }

    private HttpRequest buildJsonRequest(URI uri, Object body, String method, Duration timeout) {
        try {
            var requestBuilder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(timeout)
                    .header("Content-Type", "application/json");

            var bodyPublisher = body != null
                    ? HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body))
                    : HttpRequest.BodyPublishers.noBody();

            return switch (method) {
                case "POST" -> requestBuilder.POST(bodyPublisher).build();
                case "DELETE" -> requestBuilder.DELETE().build();
                default -> throw new IllegalArgumentException("Unsupported method: " + method);
            };
        } catch (Exception e) {
            throw new RuntimeException("Failed to build request", e);
        }
    }

    private List<JsonNode> executeSearch(Map<String, Object> searchRequest) {
        try {
            var request = buildJsonRequest(
                    URI.create(agentMemoryServerUrl + "/v1/long-term-memory/search?optimize_query=false"),
                    searchRequest,
                    "POST"
            );

            logger.debug("Executing request: {}", request);
            var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            logger.debug("Finishing search execution. Response status: {}", response.statusCode());

            if (response.statusCode() == HttpStatus.OK.value()) {
                var memories = objectMapper.readTree(response.body()).path("memories");
                if (!memories.isEmpty()) {
                    var result = new ArrayList<JsonNode>();
                    memories.forEach(result::add);
                    logger.debug("Number of memories returned: {}", memories.size());
                    return result;
                }
                return List.of();
            }

            if (response.statusCode() >= 500) {
                throw new IllegalStateException("Memory server returned HTTP " + response.statusCode());
            }
            logger.warn("Memory search returned non-200 status: {}", response.statusCode());
            return List.of();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Memory search interrupted", ex);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Memory search failed: " + ex.getClass().getSimpleName()
                    + (ex.getMessage() != null ? " - " + ex.getMessage() : ""), ex);
        }
    }

    private List<String> extractTexts(List<JsonNode> nodes) {
        return nodes.stream()
                .map(node -> node.path("text").asText())
                .filter(text -> !text.isEmpty())
                .toList();
    }

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration INGEST_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final String SHORT_TERM_MEMORY_NAMESPACE = "short-term-memory";
    private static final String LONG_TERM_MEMORY_NAMESPACE = "long-term-memory";
    private static final String KNOWLEDGE_NAMESPACE = "knowledge-base";
    private static final String MEMORY_TYPE_SEMANTIC = "semantic";
}
