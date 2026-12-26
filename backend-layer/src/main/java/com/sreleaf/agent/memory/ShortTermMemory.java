package com.sreleaf.agent.memory;

import com.sreleaf.agent.extensions.WorkingMemoryStore;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.TokenWindowChatMemory;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.openai.OpenAiTokenCountEstimator;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ShortTermMemory {

    private static final Logger logger = LoggerFactory.getLogger(ShortTermMemory.class);

    @Value("${agent.memory.server.url}")
    private String agentMemoryServerUrl;

    @Value("${langchain4j.open-ai.chat-model.model-name}")
    private String modelName;

    @Value("${chat.memory.max.tokens}")
    private int maxTokens;

    @Bean
    public ChatMemoryStore chatMemoryStore() {
        return WorkingMemoryStore.builder()
                .agentMemoryServerUrl(agentMemoryServerUrl)
                .storeAiMessages(true)
                .build();
    }

    @Bean
    public ChatMemoryProvider chatMemoryProvider(ChatMemoryStore chatMemoryStore) {
        TokenCountEstimator estimator = createTokenCountEstimator();
        return memoryId -> TokenWindowChatMemory.builder()
                .id(memoryId)
                .chatMemoryStore(chatMemoryStore)
                .maxTokens(maxTokens, estimator)
                .build();
    }

    private TokenCountEstimator createTokenCountEstimator() {
        try {
            return new OpenAiTokenCountEstimator(modelName);
        } catch (IllegalArgumentException ex) {
            logger.warn("Model '{}' is not a built-in OpenAI tokenizer name, falling back to gpt-4o-mini estimator.", modelName);
            return new OpenAiTokenCountEstimator("gpt-4o-mini");
        }
    }

}
