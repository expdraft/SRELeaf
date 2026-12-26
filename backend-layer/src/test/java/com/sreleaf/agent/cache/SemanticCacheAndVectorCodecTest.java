package com.sreleaf.agent.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SemanticCacheAndVectorCodecTest {

    private SemanticCacheService cacheService;

    @BeforeEach
    void setUp() {
        cacheService = new SemanticCacheService(null, null, null);
    }

    @Test
    void normalizeQueryShouldCanonicalizeCaseSpacesAndTrailingPunctuation() {
        String a = cacheService.normalizeQuery("What is the default port of Redis?");
        String b = cacheService.normalizeQuery("   what   is THE default port of redis???  ");
        String c = cacheService.normalizeQuery("What is the default port of Redis？！。");

        assertEquals(a, b);
        assertEquals(a, c);
        assertEquals("what is the default port of redis", a);
    }

    @Test
    void shouldBypassCacheForShortQueriesAndContextReferences() {
        assertTrue(cacheService.shouldBypassCache("hi"));
        assertTrue(cacheService.shouldBypassCache("继续刚才那个问题"));
        assertTrue(cacheService.shouldBypassCache("上面的报错怎么处理"));
        assertTrue(cacheService.shouldBypassCache("Can you elaborate on that previous error"));
        assertFalse(cacheService.shouldBypassCache("redis 默认端口号是多少"));
        assertFalse(cacheService.shouldBypassCache("what is the default port of postgresql"));
    }

    @Test
    void vectorCodecRoundTripAndCosineSimilarityShouldBeAccurate() {
        float[] v1 = new float[]{1.0f, 0.0f, 0.0f};
        float[] v2 = new float[]{0.0f, 1.0f, 0.0f};
        float[] v3 = new float[]{-1.0f, 0.0f, 0.0f};

        float[] decoded = VectorCodec.decode(VectorCodec.encode(v1));
        assertArrayEquals(v1, decoded, 1e-6f);
        assertEquals(1.0, VectorCodec.cosineSimilarity(v1, decoded), 1e-6);
        assertEquals(0.0, VectorCodec.cosineSimilarity(v1, v2), 1e-6);
        assertEquals(-1.0, VectorCodec.cosineSimilarity(v1, v3), 1e-6);
    }
}
