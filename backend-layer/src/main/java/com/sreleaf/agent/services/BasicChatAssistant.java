package com.sreleaf.agent.services;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

public interface BasicChatAssistant {

    @SystemMessage("""
            {{systemPrompt}}
            """)
    String chat(@MemoryId String memoryId, @V("systemPrompt") String systemPrompt, @UserMessage String query);

    @SystemMessage("""
            {{systemPrompt}}
            """)
    TokenStream chatStream(@MemoryId String memoryId, @V("systemPrompt") String systemPrompt, @UserMessage String query);

}
