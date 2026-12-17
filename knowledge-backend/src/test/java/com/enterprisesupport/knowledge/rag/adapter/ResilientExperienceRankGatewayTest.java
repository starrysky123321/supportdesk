package com.enterprisesupport.knowledge.rag.adapter;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.rag.port.ExperienceRankGateway.Candidate;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class ResilientExperienceRankGatewayTest {

    @Test
    void sendsAuthTruncatesTo2000Caps100AndParsesScores() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var authHeader = new AtomicReference<String>();
        var traceHeader = new AtomicReference<String>();
        var rawBody = new AtomicReference<String>();
        server.createContext("/internal/experience/rank", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            traceHeader.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            rawBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = """
                    {"scores":[{"id":"101","score":0.875},{"id":"102","score":-0.4},{"id":"unknown","score":0.99}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (var out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        try {
            var gateway = client("http://127.0.0.1:" + server.getAddress().getPort(), 1000, 1000);
            String longQuery = "Q".repeat(2500);
            List<Candidate> overLimit = IntStream.rangeClosed(101, 220)
                    .mapToObj(i -> new Candidate(String.valueOf(i), "T".repeat(2400)))
                    .toList();

            Map<String, Double> scores = gateway.rank(longQuery, overLimit, "trace-exp-1");
            assertEquals("Bearer test-idx-token", authHeader.get());
            assertEquals("trace-exp-1", traceHeader.get());

            var sentJson = new ObjectMapper().readTree(rawBody.get());
            assertEquals(2000, sentJson.path("query").asText().length());
            assertEquals(100, sentJson.path("candidates").size());
            assertEquals("101", sentJson.path("candidates").get(0).path("id").asText());
            assertEquals(2000, sentJson.path("candidates").get(0).path("text").asText().length());

            assertEquals(2, scores.size());
            assertEquals(0.875, scores.get("101"), 1e-6);
            assertEquals(-0.4, scores.get("102"), 1e-6);
            assertFalse(scores.containsKey("unknown"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToEmptyOn503EmptyScoresTimeoutAndOpenCircuit() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/experience/rank", exchange -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                byte[] body = "{\"scores\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
                return;
            }
            if (call == 2) {
                byte[] body = "unavailable".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
                return;
            }
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"scores\":[{\"id\":\"1\",\"score\":0.9}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            var breaker = new RagCircuitBreaker(2, Duration.ofSeconds(30), 1, Clock.systemUTC());
            var properties = mock(KnowledgeProperties.class);
            when(properties.indexToken()).thenReturn("test-idx-token");
            var gateway = new ResilientExperienceRankGateway(
                    RestClient.builder(),
                    properties,
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    200,
                    200,
                    "/internal/experience/rank",
                    "",
                    4,
                    breaker);

            List<Candidate> cands = List.of(new Candidate("1", "hikari timeout"));
            assertTrue(gateway.rank("hikari", cands, "t1").isEmpty());
            assertTrue(gateway.rank("hikari", cands, "t2").isEmpty());
            // Third call hits 600ms sleep > 200ms read timeout -> fails fast & opens circuit (2nd failure)
            assertTimeoutPreemptively(Duration.ofMillis(900),
                    () -> assertTrue(gateway.rank("hikari", cands, "t3").isEmpty()));
            // Circuit now open -> fails immediately without making an HTTP call
            int beforeOpenCall = calls.get();
            assertTimeoutPreemptively(Duration.ofMillis(100),
                    () -> assertTrue(gateway.rank("hikari", cands, "t4").isEmpty()));
            assertEquals(beforeOpenCall, calls.get());
        } finally {
            server.stop(0);
        }
    }

    private ResilientExperienceRankGateway client(String url, long connectMs, long readMs) {
        var properties = mock(KnowledgeProperties.class);
        when(properties.indexToken()).thenReturn("test-idx-token");
        return new ResilientExperienceRankGateway(
                RestClient.builder(),
                properties,
                url,
                connectMs,
                readMs,
                "/internal/experience/rank",
                "",
                8);
    }
}
