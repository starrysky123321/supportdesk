package com.enterprisesupport.knowledge.rag.adapter;

import com.enterprisesupport.knowledge.rag.port.RagSuggestionResult;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.domain.knowledge.port.VersionCatalog;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class ResilientExternalRagGatewayTest {
    @Test void rejectedResponseCannotBecomeAdoptable() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var sent = new java.util.concurrent.atomic.AtomicReference<String>();
        server.createContext("/internal/ask", exchange -> {
            sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                    {"status":"rejected","answer":"insufficient evidence","citations":[]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) { out.write(response); }
        });
        server.start();
        try {
            var breaker = new RagCircuitBreaker(5, Duration.ofSeconds(30), 1, Clock.systemUTC());
            var target = gateway(breaker, "http://127.0.0.1:"+server.getAddress().getPort());
            var result = target.suggestScoped("ws","DB","timeout","tr","PG","16");
            var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(sent.get());
            assertEquals("PG",payload.path("productName").asText());
            assertEquals("16",payload.path("productVersion").asText());
            assertEquals(RagSuggestionResult.Status.NO_EVIDENCE,result.status());
            assertNull(result.answer());
        } finally { server.stop(0); }
    }

    @Test void retriesTransientFailureThenSucceeds() throws Exception {
        exercise(2, RagSuggestionResult.Status.READY, 3);
    }

    @Test void degradesAfterRetriesAreExhausted() throws Exception {
        exercise(3, RagSuggestionResult.Status.DEGRADED, 3);
    }

    private void exercise(int failures, RagSuggestionResult.Status expected, int expectedCalls) throws Exception {
        var calls = new AtomicInteger();
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var authorization = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/ask", exchange -> {
            int call = calls.incrementAndGet();
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = (call <= failures ? "unavailable" : "{\"answer\":\"resolved\",\"citations\":[]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(call <= failures ? 503 : 200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            var breaker = new RagCircuitBreaker(5, Duration.ofSeconds(30), 1, Clock.systemUTC());
            var gateway = gateway(breaker, "http://127.0.0.1:" + server.getAddress().getPort());
            var result = gateway.suggestForTicket("workspace", "title", "description", "trace");
            assertEquals(expected, result.status());
            assertEquals(expectedCalls, calls.get());
            var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(requestBody.get());
            assertTrue(payload.has("indexIds"));
            assertEquals("title\n\ndescription", payload.path("query").asText());
            assertEquals(2, payload.size());
            assertEquals("Bearer test-token", authorization.get());
            if (expected == RagSuggestionResult.Status.READY) assertEquals("resolved", result.answer());
            else { assertNull(result.answer()); assertNotNull(result.degradedReason()); assertEquals(1, breaker.snapshot().consecutiveFailures()); }
        } finally { server.stop(0); }
    }

    @Test void openCircuitFailsFastWithoutHttpRequest() {
        var breaker = new RagCircuitBreaker(1, Duration.ofSeconds(30), 1, Clock.systemUTC());
        breaker.failure(breaker.tryAcquire());
        var gateway = gateway(breaker, "http://127.0.0.1:1");
        var result = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> gateway.suggestForTicket("w", "t", "d", null));
        assertEquals(RagSuggestionResult.Status.DEGRADED, result.status());
        assertEquals("Circuit open", result.degradedReason());
        assertEquals(1, breaker.snapshot().totalDegraded());
    }

    private ResilientExternalRagGateway gateway(RagCircuitBreaker breaker, String url) {
        var properties = mock(KnowledgeProperties.class);
        when(properties.indexToken()).thenReturn("test-token");
        var catalog = mock(VersionCatalog.class);
        when(catalog.publishedWorkspace(anyString())).thenReturn(new VersionCatalog.PublishedWorkspace(1, java.util.List.of(new VersionCatalog.PublishedDocument(java.util.UUID.randomUUID(), "doc", 1, "doc"))));
        return new ResilientExternalRagGateway(RestClient.builder(), properties, breaker, catalog, url, 200, 500, "/internal/ask", "");
    }
}
