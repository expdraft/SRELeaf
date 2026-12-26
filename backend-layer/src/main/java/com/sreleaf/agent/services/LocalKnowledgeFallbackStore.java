package com.sreleaf.agent.services;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class LocalKnowledgeFallbackStore {

    private static final Pattern EN_TOKEN = Pattern.compile("[a-z0-9][a-z0-9._-]{1,}");
    private static final Pattern ZH_RUN = Pattern.compile("[\\u4e00-\\u9fa5]{2,}");
    private static final Set<String> ZH_STOPWORDS = Set.of(
            "根据", "我们", "公司", "内部", "知识库", "文档", "规范", "请问", "一下",
            "什么", "多少", "分别", "哪些", "如何", "怎么", "是否", "这个", "那个", "当前"
    );

    private final ConcurrentHashMap<Long, List<String>> chunksByDocId = new ConcurrentHashMap<>();

    public void registerChunk(Long docId, String content) {
        if (docId == null || content == null || content.isBlank()) {
            return;
        }
        chunksByDocId.compute(docId, (k, existing) -> {
            List<String> list = existing != null ? new ArrayList<>(existing) : new ArrayList<>();
            list.add(content);
            return list;
        });
    }

    public void replaceDocChunks(Long docId, List<String> chunks) {
        if (docId == null) {
            return;
        }
        if (chunks == null || chunks.isEmpty()) {
            chunksByDocId.remove(docId);
        } else {
            chunksByDocId.put(docId, new ArrayList<>(chunks));
        }
    }

    public void removeDoc(Long docId) {
        if (docId != null) {
            chunksByDocId.remove(docId);
        }
    }

    public List<String> search(String query, int limit) {
        if (query == null || query.isBlank() || chunksByDocId.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<String> enTerms = extractEnglishTerms(query);
        List<String> zhBigrams = extractChineseBigrams(query);
        if (enTerms.isEmpty() && zhBigrams.isEmpty()) {
            return List.of();
        }

        List<Map.Entry<String, Double>> scored = new ArrayList<>();
        for (List<String> docChunks : chunksByDocId.values()) {
            for (String chunk : docChunks) {
                double score = scoreChunk(chunk, enTerms, zhBigrams);
                if (score >= 0.35) {
                    scored.add(Map.entry(chunk, score));
                }
            }
        }
        scored.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed());
        return scored.stream().limit(limit).map(Map.Entry::getKey).toList();
    }

    private double scoreChunk(String chunk, List<String> enTerms, List<String> zhBigrams) {
        String lower = chunk.toLowerCase(Locale.ROOT);
        int enHits = 0;
        for (String t : enTerms) {
            if (lower.contains(t)) {
                enHits++;
            }
        }
        int zhHits = 0;
        for (String bg : zhBigrams) {
            if (lower.contains(bg)) {
                zhHits++;
            }
        }
        double enRatio = enTerms.isEmpty() ? 0.0 : (double) enHits / enTerms.size();
        double zhRatio = zhBigrams.isEmpty() ? 0.0 : (double) zhHits / zhBigrams.size();
        if (!enTerms.isEmpty() && enHits > 0) {
            return Math.max(enRatio, 0.4 + 0.4 * enRatio + 0.2 * zhRatio);
        }
        if (enTerms.isEmpty()) {
            return zhHits >= 2 ? zhRatio : 0.0;
        }
        return zhHits >= 3 ? zhRatio * 0.6 : 0.0;
    }

    private List<String> extractEnglishTerms(String text) {
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        Matcher m = EN_TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String tok = m.group();
            if (tok.length() >= 3) {
                terms.add(tok);
            }
        }
        return new ArrayList<>(terms);
    }

    private List<String> extractChineseBigrams(String text) {
        LinkedHashSet<String> bigrams = new LinkedHashSet<>();
        Matcher m = ZH_RUN.matcher(text);
        while (m.find()) {
            String run = m.group();
            for (int i = 0; i < run.length() - 1; i++) {
                String bg = run.substring(i, i + 2);
                if (!ZH_STOPWORDS.contains(bg)) {
                    bigrams.add(bg);
                }
            }
        }
        return new ArrayList<>(bigrams);
    }
}
