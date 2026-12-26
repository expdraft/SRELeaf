package com.sreleaf.agent.ratelimit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RateLimit {

    int rpm() default 20;

    long tpm() default 20000L;

    int windowSeconds() default 60;

    String keyPrefix() default "ops:rl";
}
