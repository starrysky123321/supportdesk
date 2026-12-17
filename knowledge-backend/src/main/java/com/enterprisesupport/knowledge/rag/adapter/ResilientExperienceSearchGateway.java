package com.enterprisesupport.knowledge.rag.adapter;

import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.rag.port.ExperienceSearchGateway;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Resilient HTTP/1.1 client for persistent pgvector experience indexing and full-recall search.
 * Degrades search cleanly to unavailable so callers fall back to SQL LIMIT 100 + /rank + Dice.
 */
@Service
public class ResilientExperienceSearchGateway implements ExperienceSearchGateway {
    static final int MAX_TEXT_CHARS = 2000;

    private final RestClient searchClient;
    private final RestClient indexClient;
    private final String searchPath;
    private final String indexPath;
    private final RagCircuitBreaker searchBreaker;
    private final Semaphore searchInFlight;
    private final String expectedModel;

    @Autowired
    public ResilientExperienceSearchGateway(
            RestClient.Builder builder,
            KnowledgeProperties properties,
            @Value("${knowledge.rag.base-url:}") String url,
            @Value("${knowledge.rag.token:}") String token,
            @Value("${knowledge.rag.experience-search-path:/internal/experience/search}") String searchPath,
            @Value("${knowledge.rag.experience-index-path:/internal/experience/index}") String indexPath,
            @Value("${knowledge.rag.experience-connect-timeout-ms:1000}") long connectMs,
            @Value("${knowledge.rag.experience-search-timeout-ms:3500}") long searchReadMs,
            @Value("${knowledge.rag.experience-index-timeout-ms:10000}") long indexReadMs,
            @Value("${knowledge.rag.experience-max-concurrency:16}") int maxConcurrency,
            @Value("${knowledge.rag.experience-model:}") String expectedModel) {
        this(
                builder,
                properties,
                url,
                token,
                searchPath,
                indexPath,
                connectMs,
                searchReadMs,
                indexReadMs,
                maxConcurrency,
                expectedModel,
                new RagCircuitBreaker(3, Duration.ofSeconds(15), 1, Clock.systemUTC()));
    }

    ResilientExperienceSearchGateway(
            RestClient.Builder builder,
            KnowledgeProperties properties,
            String url,
            String token,
            String searchPath,
            String indexPath,
            long connectMs,
            long searchReadMs,
            long indexReadMs,
            int maxConcurrency,
            String expectedModel,
            RagCircuitBreaker searchBreaker) {
        String baseUrl = (url == null || url.isBlank()) ? properties.indexUrl().toString() : url;
        String authToken = (token == null || token.isBlank()) ? properties.indexToken() : token;
        this.searchClient = buildClient(builder, baseUrl, authToken, connectMs, searchReadMs);
        this.indexClient = buildClient(builder, baseUrl, authToken, connectMs, indexReadMs);
        this.searchPath = (searchPath == null || searchPath.isBlank()) ? "/internal/experience/search" : searchPath;
        this.indexPath = (indexPath == null || indexPath.isBlank()) ? "/internal/experience/index" : indexPath;
        this.searchBreaker = searchBreaker;
        this.searchInFlight = new Semaphore(Math.max(1, maxConcurrency));
        this.expectedModel = (expectedModel == null || expectedModel.isBlank()) ? null : expectedModel.strip();
    }

    private static RestClient buildClient(
            RestClient.Builder builder, String baseUrl, String authToken, long connectMs, long readMs) {
        var httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(50L, connectMs)))
                .build();
        var factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(Math.max(100L, readMs)));
        return builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeaders(h -> h.setBearerAuth(authToken))
                .build();
    }

    @Override
    public SearchResult search(
            String workspaceId,
            String product,
            String productVersion,
            Long excludeTicketId,
            String queryText,
            int topK,
            String traceId) {
        String ws = clean(workspaceId);
        String prod = clean(product);
        String prodVer = clean(productVersion);
        String query = truncate(queryText, MAX_TEXT_CHARS);
        if (ws == null || prod == null || prodVer == null || query.isBlank()) {
            return SearchResult.unavailable();
        }
        if (!searchInFlight.tryAcquire()) {
            return SearchResult.unavailable();
        }
        var permit = searchBreaker.tryAcquire();
        if (permit == null) {
            searchInFlight.release();
            return SearchResult.unavailable();
        }
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("workspaceId", ws);
            body.put("product", prod);
            body.put("productVersion", prodVer);
            body.put("query", query);
            body.put("topK", Math.max(1, Math.min(200, topK)));
            if (excludeTicketId != null && excludeTicketId > 0) {
                body.put("excludeTicketId", excludeTicketId);
            }
            if (expectedModel != null) {
                body.put("model", expectedModel);
            }

            var request = searchClient.post().uri(searchPath).body(body);
            if (traceId != null && !traceId.isBlank()) {
                request.header("X-Trace-Id", traceId);
            }
            JsonNode root = request.retrieve().body(JsonNode.class);
            if (root == null || !root.isObject()) {
                searchBreaker.failure(permit);
                return SearchResult.unavailable();
            }
            String model = root.path("model").asText(null);
            JsonNode hitsNode = root.path("hits");
            if (!hitsNode.isArray()) {
                searchBreaker.failure(permit);
                return SearchResult.unavailable();
            }
            List<SearchHit> hits = new ArrayList<>();
            Set<Long> seenIds = new HashSet<>();
            for (JsonNode entry : hitsNode) {
                if (!entry.isObject()) {
                    continue;
                }
                long ticketId = entry.path("ticketId").asLong(-1L);
                if (ticketId <= 0 || (excludeTicketId != null && excludeTicketId.equals(ticketId))) {
                    continue;
                }
                if (!seenIds.add(ticketId)) {
                    continue;
                }
                int rev = entry.path("solutionRevision").asInt(0);
                JsonNode scoreNode = entry.get("score");
                if (scoreNode == null || !scoreNode.isNumber()) {
                    continue;
                }
                double s = scoreNode.asDouble();
                if (!Double.isFinite(s)) {
                    continue;
                }
                hits.add(new SearchHit(ticketId, rev, Math.max(-1.0, Math.min(1.0, s))));
            }
            searchBreaker.success(permit);
            return new SearchResult(true, model, List.copyOf(hits));
        } catch (RuntimeException ex) {
            searchBreaker.failure(permit);
            return SearchResult.unavailable();
        } finally {
            searchInFlight.release();
        }
    }

    @Override
    public IndexResult index(IndexCommand command, String traceId) {
        if (command == null || command.ticketId() == null || command.ticketId() <= 0) {
            throw new NonRetryableSyncException("Invalid experience index ticket reference", 400);
        }
        Map<String, Object> body = new HashMap<>();
        body.put("ticketId", command.ticketId());
        body.put("businessVersion", command.businessVersion());
        body.put("solutionRevision", command.solutionRevision());
        body.put("operation", command.operation());
        if (clean(command.workspaceId()) != null) {
            body.put("workspaceId", command.workspaceId().strip());
        }
        if (clean(command.product()) != null) {
            body.put("product", command.product().strip());
        }
        if (clean(command.productVersion()) != null) {
            body.put("productVersion", command.productVersion().strip());
        }
        if ("UPSERT".equals(command.operation())) {
            String text = truncate(command.text(), MAX_TEXT_CHARS);
            if (text.isBlank()) {
                throw new NonRetryableSyncException("Missing text for experience index upsert", 422);
            }
            body.put("text", text);
        }
        try {
            var request = indexClient.post().uri(indexPath).body(body);
            if (traceId != null && !traceId.isBlank()) {
                request.header("X-Trace-Id", traceId);
            }
            JsonNode root = request.retrieve().body(JsonNode.class);
            if (root == null || !root.isObject()) {
                throw new SyncException("Experience index returned invalid response", 502, true);
            }
            return new IndexResult(
                    root.path("status").asText("applied"),
                    root.path("applied").asBoolean(false),
                    root.path("businessVersion").asInt(command.businessVersion()),
                    root.path("model").asText(null));
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            boolean retryable = status == 408 || status == 429 || status >= 500;
            if (!retryable) {
                throw new NonRetryableSyncException("Experience index HTTP " + status, status);
            }
            throw new SyncException("Experience index HTTP " + status, status, true);
        } catch (RestClientException ex) {
            throw new SyncException("Experience index request failed", 503, true);
        }
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String truncate(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        String trimmed = value.strip();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars);
    }
}
