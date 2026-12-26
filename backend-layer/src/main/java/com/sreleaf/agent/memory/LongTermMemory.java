package com.sreleaf.agent.memory;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.scoring.ScoringModel;
import dev.langchain4j.model.scoring.onnx.OnnxScoringModel;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.aggregator.ContentAggregator;
import dev.langchain4j.rag.content.aggregator.ReRankingContentAggregator;
import dev.langchain4j.rag.content.injector.ContentInjector;
import dev.langchain4j.rag.content.injector.DefaultContentInjector;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.router.LanguageModelQueryRouter;
import dev.langchain4j.rag.query.router.QueryRouter;
import dev.langchain4j.rag.query.transformer.CompressingQueryTransformer;
import dev.langchain4j.rag.query.transformer.QueryTransformer;
import com.sreleaf.agent.config.ModelManager;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.observability.RagLatencyTracker;
import com.sreleaf.agent.security.MemoryIdUtil;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.services.MemoryService;
import dev.langchain4j.rag.query.Query;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

@Configuration
public class LongTermMemory {

    private static final Logger logger = LoggerFactory.getLogger(LongTermMemory.class);

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private ModelManager modelManager;

    @Autowired
    private AiMetricsRecorder aiMetricsRecorder;

    @Autowired
    private RagLatencyTracker ragLatencyTracker;

    @Bean
    public ScoringModel scoringModel() {
        return new OnnxScoringModel(
                modelManager.getModelPath(),
                modelManager.getTokenizerPath()
        );
    }

    @Bean
    public RetrievalAugmentor getRetrievalAugmentor(@Qualifier("primaryChatModel") ChatModel chatModel,
                                                    ScoringModel scoringModel) {
        QueryTransformer queryTransformer = new CompressingQueryTransformer(chatModel);

        ContentInjector contentInjector = DefaultContentInjector.builder()
                .promptTemplate(PromptTemplate.from("{{userMessage}}\n\n[Context]\n{{contents}}"))
                .build();

        Map<ContentRetriever, String> retrieversToDesc = Map.of(
                getLongTermMemories(), "User specific memories like preferences, events, and interactions",
                getGeneralKnowledgeBase(), "General knowledge base (not really user related) with facts and data"
        );
        QueryRouter queryRouter = LanguageModelQueryRouter.builder()
                .chatModel(chatModel)
                .retrieverToDescription(retrieversToDesc)
                .fallbackStrategy(LanguageModelQueryRouter.FallbackStrategy.ROUTE_TO_ALL)
                .build();

        ContentAggregator contentAggregator = ReRankingContentAggregator.builder()
                .scoringModel(scoringModel)
                .minScore(0.8)
                .build();

        RetrievalAugmentor delegate = DefaultRetrievalAugmentor.builder()
                .queryTransformer(queryTransformer)
                .contentInjector(contentInjector)
                .queryRouter(queryRouter)
                .contentAggregator(contentAggregator)
                .build();

        return augmentationRequest -> {
            long startNanos = System.nanoTime();
            try {
                return delegate.augment(augmentationRequest);
            } finally {
                long elapsedNanos = System.nanoTime() - startNanos;
                aiMetricsRecorder.recordRagRetrieval(elapsedNanos);
                Object memId = augmentationRequest.metadata() != null
                        ? augmentationRequest.metadata().chatMemoryId()
                        : null;
                if (memId != null) {
                    ragLatencyTracker.record(memId.toString(), elapsedNanos / 1_000_000L);
                }
            }
        };
    }

    private ContentRetriever getLongTermMemories() {
        return query -> {
            String resolvedUserId = resolveUserId(query);
            if (resolvedUserId == null) {
                logger.warn("Unable to resolve userId for long-term memory retrieval; skipping user memory lookup.");
                return List.of();
            }
            return memoryService.searchUserMemories(resolvedUserId, query.text())
                    .stream()
                    .map(Content::from)
                    .toList();
        };
    }

    private String resolveUserId(Query query) {
        if (query != null && query.metadata() != null) {
            String fromMemoryId = MemoryIdUtil.extractUserId(query.metadata().chatMemoryId());
            if (fromMemoryId != null) {
                return fromMemoryId;
            }
        }
        Long contextUserId = UserContext.getUserId();
        return contextUserId != null ? String.valueOf(contextUserId) : null;
    }

    private ContentRetriever getGeneralKnowledgeBase() {
        return query -> memoryService.searchKnowledgeBase(query.text())
                .stream()
                .map(Content::from)
                .toList();
    }
}
