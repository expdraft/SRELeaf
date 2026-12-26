package com.sreleaf.agent.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class MemoryServiceRetryTest {

    @Test
    void storeKnowledgeBaseChunkRetriesOnceOnTransientHttpKeepAliveEof() {
        AtomicInteger calls = new AtomicInteger();
        HttpClient flakyClient = new StubHttpClient(calls);
        LocalKnowledgeFallbackStore fallbackStore = new LocalKnowledgeFallbackStore();

        MemoryService service = new MemoryService();
        ReflectionTestUtils.setField(service, "httpClient", flakyClient);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(service, "localKnowledgeFallbackStore", fallbackStore);
        ReflectionTestUtils.setField(service, "agentMemoryServerUrl", "http://127.0.0.1:18000");

        service.storeKnowledgeBaseChunk(3L, 1L, 1, "k8s-prod-sh readinessProbe /actuator/health/readiness");

        assertEquals(2, calls.get(), "Expected transient IOException to succeed on retry");
        assertFalse(fallbackStore.search("k8s-prod-sh readinessProbe", 3).isEmpty());
    }

    private static class StubHttpClient extends HttpClient {
        private final AtomicInteger calls;

        StubHttpClient(AtomicInteger calls) {
            this.calls = calls;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
            if (calls.incrementAndGet() == 1) {
                throw new IOException("HTTP/1.1 header parser received no bytes");
            }
            return (HttpResponse<T>) new OkStringResponse(request, "{\"status\":\"ok\"}");
        }

        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h) { throw new UnsupportedOperationException(); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h, HttpResponse.PushPromiseHandler<T> p) { throw new UnsupportedOperationException(); }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { return null; }
        @Override public SSLParameters sslParameters() { return null; }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
    }

    private record OkStringResponse(HttpRequest request, String body) implements HttpResponse<String> {
        @Override public int statusCode() { return 200; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (k, v) -> true); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
}
