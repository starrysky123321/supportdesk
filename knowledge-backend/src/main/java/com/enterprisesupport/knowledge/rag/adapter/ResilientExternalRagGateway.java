package com.enterprisesupport.knowledge.rag.adapter;

import com.enterprisesupport.knowledge.rag.port.RagGateway;

import com.enterprisesupport.knowledge.rag.port.RagHealthStatus;

import com.enterprisesupport.knowledge.rag.port.RagSuggestionResult;
import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.domain.knowledge.port.VersionCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.*;
@Service
public class ResilientExternalRagGateway implements RagGateway {
    private final RestClient client; private final RagCircuitBreaker breaker; private final VersionCatalog catalog; private final String askPath;
    public ResilientExternalRagGateway(RestClient.Builder builder, KnowledgeProperties properties, RagCircuitBreaker breaker, VersionCatalog catalog,
            @Value("${knowledge.rag.base-url:}") String url, @Value("${knowledge.rag.connect-timeout-ms:2000}") long connectMs,
            @Value("${knowledge.rag.read-timeout-ms:5000}") long readMs,
            @Value("${knowledge.rag.ask-path:/internal/ask}") String askPath, @Value("${knowledge.rag.token:}") String token) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(connectMs)).build());
        factory.setReadTimeout(Duration.ofMillis(readMs));
        this.client = builder.clone().baseUrl(url.isBlank() ? properties.indexUrl().toString() : url).requestFactory(factory).defaultHeaders(h -> h.setBearerAuth(token.isBlank() ? properties.indexToken() : token)).build();
        this.breaker = breaker; this.catalog = catalog; this.askPath = askPath;
    }
    @Override public RagSuggestionResult suggestForTicket(String workspaceId, String title, String description, String traceId) {
        return suggestScoped(workspaceId, title, description, traceId, null, null);
    }
    @Override public RagSuggestionResult suggestScoped(String workspaceId, String title, String description,
            String traceId, String product, String productVersion) {
        long start = System.nanoTime(); var permit = breaker.tryAcquire();
        if (permit == null) return degraded("Circuit open", start);
        try {
            for (int attempt = 0; ; attempt++) {
                try {
                    var ids = catalog.publishedWorkspace(workspaceId).documents().stream().map(VersionCatalog.PublishedDocument::indexId).toList();
                    if (ids.isEmpty()) { breaker.success(permit); return new RagSuggestionResult(RagSuggestionResult.Status.NO_EVIDENCE, null, null, elapsed(start), null); }
                    String query = title + "\n\n" + description;
                    if (query.length() > 4000) query = query.substring(0, 4000);
                    Map<String,Object> payload = new java.util.HashMap<>();
                    payload.put("indexIds", ids);
                    payload.put("query", query);
                    if (product != null) payload.put("productName", product);
                    if (productVersion != null) payload.put("productVersion", productVersion);
                    var request = client.post().uri(askPath).body(payload);
                    if (traceId != null && !traceId.isBlank()) request.header("X-Trace-Id", traceId);
                    JsonNode result = request.retrieve().body(JsonNode.class);
                    if (result == null || !result.isObject()) throw new IllegalStateException("Invalid RAG response");
                    JsonNode data = result.has("data") && result.get("data").isObject() ? result.get("data") : result;
                    String failureReason = data.path("failure_reason").isMissingNode() || data.path("failure_reason").isNull()
                            ? null : data.path("failure_reason").asText(null);
                    int attempts = data.path("retrieval_attempts").asInt(1);
                    String refinedQuery = data.path("refined_query").isMissingNode() || data.path("refined_query").isNull()
                            ? null : data.path("refined_query").asText(null);
                    boolean conflict = data.path("conflict_detected").asBoolean(false)
                            || "CONFLICT".equalsIgnoreCase(data.path("decision").asText(""))
                            || "conflicting_evidence".equals(failureReason);
                    if ("rejected".equals(data.path("status").asText())) {
                        breaker.success(permit);
                        if (conflict) {
                            String notice = data.path("answer").asText("");
                            return new RagSuggestionResult(
                                    RagSuggestionResult.Status.CONFLICT,
                                    notice.isBlank() ? null : notice,
                                    null,
                                    elapsed(start),
                                    null,
                                    failureReason != null ? failureReason : "conflicting_evidence",
                                    attempts,
                                    refinedQuery);
                        }
                        return new RagSuggestionResult(
                                RagSuggestionResult.Status.NO_EVIDENCE,
                                null, null, elapsed(start), null, failureReason, attempts, refinedQuery);
                    }
                    String answer = data.path("answer").asText(""); JsonNode citations = data.path("citations");
                    breaker.success(permit);
                    return new RagSuggestionResult(
                            answer.isBlank() ? RagSuggestionResult.Status.NO_EVIDENCE : RagSuggestionResult.Status.READY,
                            answer.isBlank() ? null : answer,
                            citations.isMissingNode() || citations.isNull() ? null : citations.toString(),
                            elapsed(start), null, answer.isBlank() ? failureReason : null, attempts, refinedQuery);
                } catch (RestClientException ex) {
                    boolean retryable = ex instanceof ResourceAccessException || ex instanceof RestClientResponseException response && response.getStatusCode().is5xxServerError();
                    if (!retryable || attempt >= 2) throw ex;
                    try { Thread.sleep(100L << attempt); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("Interrupted", interrupted); }
                }
            }
        } catch (RuntimeException ex) { breaker.failure(permit); return degraded(ex.getClass().getSimpleName(), start); }
    }
    private RagSuggestionResult degraded(String reason, long start) { breaker.recordDegraded(); return RagSuggestionResult.degraded(reason, elapsed(start)); }
    private static long elapsed(long start) { return (System.nanoTime() - start) / 1_000_000; }
    @Override public RagHealthStatus health() { return new RagHealthStatus(!breaker.isOpen(), breaker.snapshot()); }
}
