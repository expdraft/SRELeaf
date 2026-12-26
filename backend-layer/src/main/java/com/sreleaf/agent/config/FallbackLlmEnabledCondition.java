package com.sreleaf.agent.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

public class FallbackLlmEnabledCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        boolean enabled = Boolean.parseBoolean(env.getProperty("llm.fallback.enabled", "false"));
        String apiKey = env.getProperty("llm.fallback.api-key", "");
        return enabled && !apiKey.isBlank();
    }
}
