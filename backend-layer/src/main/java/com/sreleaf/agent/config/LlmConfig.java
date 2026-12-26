package com.sreleaf.agent.config;

import com.sreleaf.agent.services.BasicChatAssistant;
import com.sreleaf.agent.tools.McpToolManager;
import com.sreleaf.agent.tools.OpsTelemetryTool;
import com.sreleaf.agent.tools.OpsTicketTool;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.service.AiServices;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
import java.util.List;

@Configuration
public class LlmConfig {

    @Value("${langchain4j.open-ai.chat-model.base-url:https://api.openai.com/v1}")
    private String primaryBaseUrl;

    @Value("${langchain4j.open-ai.chat-model.api-key:demo}")
    private String primaryApiKey;

    @Value("${langchain4j.open-ai.chat-model.model-name:gpt-4o-mini}")
    private String primaryModelName;

    @Value("${langchain4j.open-ai.chat-model.max-tokens:4096}")
    private Integer primaryMaxTokens;

    @Value("${langchain4j.open-ai.chat-model.temperature:0.7}")
    private Double primaryTemperature;

    @Value("${langchain4j.open-ai.streaming-chat-model.base-url:${langchain4j.open-ai.chat-model.base-url:https://api.openai.com/v1}}")
    private String primaryStreamingBaseUrl;

    @Value("${langchain4j.open-ai.streaming-chat-model.api-key:${langchain4j.open-ai.chat-model.api-key:demo}}")
    private String primaryStreamingApiKey;

    @Value("${langchain4j.open-ai.streaming-chat-model.model-name:${langchain4j.open-ai.chat-model.model-name:gpt-4o-mini}}")
    private String primaryStreamingModelName;

    @Value("${langchain4j.open-ai.streaming-chat-model.max-tokens:${langchain4j.open-ai.chat-model.max-tokens:4096}}")
    private Integer primaryStreamingMaxTokens;

    @Value("${langchain4j.open-ai.streaming-chat-model.temperature:${langchain4j.open-ai.chat-model.temperature:0.7}}")
    private Double primaryStreamingTemperature;

    @Value("${llm.fallback.base-url:}")
    private String fallbackBaseUrl;

    @Value("${llm.fallback.api-key:}")
    private String fallbackApiKey;

    @Value("${llm.fallback.model-name:gpt-4o-mini}")
    private String fallbackModelName;

    @Value("${llm.timeout-seconds:45}")
    private long llmTimeoutSeconds;

    @Bean("primaryChatModel")
    @Primary
    public ChatModel primaryChatModel(ObjectProvider<ChatModelListener> listenerProvider) {
        List<ChatModelListener> listeners = listenerProvider.orderedStream().toList();
        return OpenAiChatModel.builder()
                .baseUrl(primaryBaseUrl)
                .apiKey(primaryApiKey)
                .modelName(primaryModelName)
                .maxTokens(primaryMaxTokens)
                .temperature(primaryTemperature)
                .timeout(Duration.ofSeconds(Math.max(5L, llmTimeoutSeconds)))
                .maxRetries(0)
                .listeners(listeners)
                .build();
    }

    @Bean("primaryStreamingChatModel")
    @Primary
    public StreamingChatModel primaryStreamingChatModel(ObjectProvider<ChatModelListener> listenerProvider) {
        List<ChatModelListener> listeners = listenerProvider.orderedStream().toList();
        return OpenAiStreamingChatModel.builder()
                .baseUrl(primaryStreamingBaseUrl)
                .apiKey(primaryStreamingApiKey)
                .modelName(primaryStreamingModelName)
                .maxTokens(primaryStreamingMaxTokens)
                .temperature(primaryStreamingTemperature)
                .timeout(Duration.ofSeconds(Math.max(5L, llmTimeoutSeconds)))
                .listeners(listeners)
                .build();
    }

    @Bean("primaryChatAssistant")
    @Primary
    public BasicChatAssistant primaryChatAssistant(
            @Qualifier("primaryChatModel") ChatModel primaryChatModel,
            @Qualifier("primaryStreamingChatModel") StreamingChatModel primaryStreamingChatModel,
            ChatMemoryProvider chatMemoryProvider,
            RetrievalAugmentor retrievalAugmentor,
            OpsTicketTool opsTicketTool,
            OpsTelemetryTool opsTelemetryTool,
            McpToolManager mcpToolManager) {
        return buildAssistant(
                primaryChatModel, primaryStreamingChatModel,
                chatMemoryProvider, retrievalAugmentor,
                opsTicketTool, opsTelemetryTool, mcpToolManager
        );
    }

    @Bean("fallbackChatModel")
    @Conditional(FallbackLlmEnabledCondition.class)
    public ChatModel fallbackChatModel(ObjectProvider<ChatModelListener> listenerProvider) {
        List<ChatModelListener> listeners = listenerProvider.orderedStream().toList();
        String resolvedBaseUrl = (fallbackBaseUrl == null || fallbackBaseUrl.isBlank()) ? primaryBaseUrl : fallbackBaseUrl;
        return OpenAiChatModel.builder()
                .baseUrl(resolvedBaseUrl)
                .apiKey(fallbackApiKey)
                .modelName(fallbackModelName)
                .maxTokens(primaryMaxTokens)
                .temperature(primaryTemperature)
                .timeout(Duration.ofSeconds(Math.max(5L, llmTimeoutSeconds)))
                .maxRetries(0)
                .listeners(listeners)
                .build();
    }

    @Bean("fallbackStreamingChatModel")
    @Conditional(FallbackLlmEnabledCondition.class)
    public StreamingChatModel fallbackStreamingChatModel(ObjectProvider<ChatModelListener> listenerProvider) {
        List<ChatModelListener> listeners = listenerProvider.orderedStream().toList();
        String resolvedBaseUrl = (fallbackBaseUrl == null || fallbackBaseUrl.isBlank()) ? primaryBaseUrl : fallbackBaseUrl;
        return OpenAiStreamingChatModel.builder()
                .baseUrl(resolvedBaseUrl)
                .apiKey(fallbackApiKey)
                .modelName(fallbackModelName)
                .maxTokens(primaryMaxTokens)
                .temperature(primaryTemperature)
                .timeout(Duration.ofSeconds(Math.max(5L, llmTimeoutSeconds)))
                .listeners(listeners)
                .build();
    }

    @Bean("fallbackChatAssistant")
    @Conditional(FallbackLlmEnabledCondition.class)
    public BasicChatAssistant fallbackChatAssistant(
            @Qualifier("fallbackChatModel") ChatModel fallbackChatModel,
            @Qualifier("fallbackStreamingChatModel") StreamingChatModel fallbackStreamingChatModel,
            ChatMemoryProvider chatMemoryProvider,
            RetrievalAugmentor retrievalAugmentor,
            OpsTicketTool opsTicketTool,
            OpsTelemetryTool opsTelemetryTool,
            McpToolManager mcpToolManager) {
        return buildAssistant(
                fallbackChatModel, fallbackStreamingChatModel,
                chatMemoryProvider, retrievalAugmentor,
                opsTicketTool, opsTelemetryTool, mcpToolManager
        );
    }

    private BasicChatAssistant buildAssistant(
            ChatModel chatModel,
            StreamingChatModel streamingChatModel,
            ChatMemoryProvider chatMemoryProvider,
            RetrievalAugmentor retrievalAugmentor,
            OpsTicketTool opsTicketTool,
            OpsTelemetryTool opsTelemetryTool,
            McpToolManager mcpToolManager) {
        AiServices<BasicChatAssistant> builder = AiServices.builder(BasicChatAssistant.class)
                .chatModel(chatModel)
                .streamingChatModel(streamingChatModel)
                .chatMemoryProvider(chatMemoryProvider)
                .retrievalAugmentor(retrievalAugmentor)
                .tools(opsTicketTool, opsTelemetryTool)
                .maxSequentialToolsInvocations(5);
        if (mcpToolManager != null && mcpToolManager.getToolProvider() != null) {
            builder.toolProvider(mcpToolManager.getToolProvider());
        }
        return builder.build();
    }
}
