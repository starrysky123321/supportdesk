package com.enterprisesupport.knowledge.rag.adapter;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.enterprisesupport.knowledge.domain.knowledge.port.VersionCatalog;
import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.rag.port.RagSuggestionResult;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class ResilientExternalRagGatewayDecisionTest {
    private HttpServer server;
    private final AtomicInteger statusCode = new AtomicInteger(200);
    private final AtomicReference<String> bodyJson = new AtomicReference<>("{}");
    private ResilientExternalRagGateway gateway;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/ask", ex -> {
            byte[] payload = bodyJson.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(statusCode.get(), payload.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(payload);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        var props = new KnowledgeProperties(
                "api-token-must-be-at-least-32-chars-long",
                "index-token-must-be-at-least-32-chars",
                URI.create(baseUrl),
                2, 1, false, 1, (short) 1, 8, 4, 2,
                new KnowledgeProperties.PdfStorage("database", "./blobs"),
                new KnowledgeProperties.SearchCache(false, 30, 128, "v1"),
                new KnowledgeProperties.RateLimit(false, new KnowledgeProperties.Budget(100, 10),
                        new KnowledgeProperties.Budget(100, 10)));
        var catalog = mock(VersionCatalog.class);
        when(catalog.publishedWorkspace("ws")).thenReturn(new VersionCatalog.PublishedWorkspace(
                1L, List.of(new VersionCatalog.PublishedDocument(UUID.randomUUID(), "doc-1", 1L, "kb.md"))));
        gateway = new ResilientExternalRagGateway(
                RestClient.builder(), props, new RagCircuitBreaker(5, 30, 2), catalog,
                baseUrl, 1000, 2000, "/internal/ask", "test-index-token-over-32-characters-long");
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void mapsReadyConflictNoEvidenceAndDegradedStrictly() {
        statusCode.set(200);
        bodyJson.set("{\"status\":\"ok\",\"answer\":\"Set idleTimeout to 30s [doc-1:c1]\",\"citations\":[{\"doc_id\":\"doc-1\",\"chunk_id\":\"c1\"}],\"retrieval_attempts\":1}");
        var ready = gateway.suggestScoped("ws", "Timeout", "Check idleTimeout", "tr-1", "Gateway", "3.2");
        assertEquals(RagSuggestionResult.Status.READY, ready.status());
        assertTrue(ready.answer().contains("30s"));
        assertTrue(ready.citationsJson().contains("doc-1"));

        bodyJson.set("{\"status\":\"rejected\",\"decision\":\"CONFLICT\",\"conflict_detected\":true,\"failure_reason\":\"conflicting_evidence\",\"answer\":\"文档结论冲突\",\"citations\":[],\"retrieval_attempts\":2,\"refined_query\":\"Gateway 3.2 idleTimeout\"}");
        var conflict = gateway.suggestScoped("ws", "Timeout", "Conflicting idleTimeout", "tr-2", "Gateway", "3.2");
        assertEquals(RagSuggestionResult.Status.CONFLICT, conflict.status());
        assertEquals("conflicting_evidence", conflict.failureReason());
        assertEquals(2, conflict.retrievalAttempts());

        bodyJson.set("{\"status\":\"rejected\",\"decision\":\"NO_EVIDENCE\",\"conflict_detected\":false,\"failure_reason\":\"insufficient_evidence\",\"citations\":[],\"retrieval_attempts\":2}");
        var noEv = gateway.suggestScoped("ws", "Unknown", "No matching doc", "tr-3", "Gateway", "3.2");
        assertEquals(RagSuggestionResult.Status.NO_EVIDENCE, noEv.status());
        assertEquals("insufficient_evidence", noEv.failureReason());

        statusCode.set(503);
        bodyJson.set("{\"detail\":\"unavailable\"}");
        var degraded = gateway.suggestScoped("ws", "Timeout", "Downstream down", "tr-4", "Gateway", "3.2");
        assertEquals(RagSuggestionResult.Status.DEGRADED, degraded.status());
        assertNotEquals(RagSuggestionResult.Status.NO_EVIDENCE, degraded.status());
    }
}
