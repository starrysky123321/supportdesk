package com.enterprisesupport.knowledge.rag.adapter;

import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.rag.port.ExperienceRankGateway;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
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

/**
 * Calls POST /internal/experience/rank using the same host, Bearer auth, and trace propagation as /internal/ask,
 * with short timeouts, bounded concurrency, and fail-fast circuit breaking so callers degrade cleanly to Dice.
 */
@Service
public class ResilientExperienceRankGateway implements ExperienceRankGateway {
    static final int MAX_CANDIDATES = 100;
    static final int MAX_TEXT_CHARS = 2000;

    private final RestClient client;
    private final String rankPath;
    private final RagCircuitBreaker breaker;
    private final Semaphore inFlight;

    @Autowired
    public ResilientExperienceRankGateway(
            RestClient.Builder builder,
            KnowledgeProperties properties,
            @Value("${knowledge.rag.base-url:}") String url,
            @Value("${knowledge.rag.experience-connect-timeout-ms:1000}") long connectMs,
            @Value("${knowledge.rag.experience-read-timeout-ms:1500}") long readMs,
            @Value("${knowledge.rag.experience-rank-path:/internal/experience/rank}") String rankPath,
            @Value("${knowledge.rag.token:}") String token,
            @Value("${knowledge.rag.experience-max-concurrency:16}") int maxConcurrency) {
        this(
                builder,
                properties,
                url,
                connectMs,
                readMs,
                rankPath,
                token,
                maxConcurrency,
                new RagCircuitBreaker(3, Duration.ofSeconds(15), 1, Clock.systemUTC()));
    }

    ResilientExperienceRankGateway(
            RestClient.Builder builder,
            KnowledgeProperties properties,
            String url,
            long connectMs,
            long readMs,
            String rankPath,
            String token,
            int maxConcurrency,
            RagCircuitBreaker breaker) {
        var factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(Math.max(50L, connectMs))).build());
        factory.setReadTimeout(Duration.ofMillis(Math.max(100L, readMs)));
        String baseUrl = (url == null || url.isBlank()) ? properties.indexUrl().toString() : url;
        String authToken = (token == null || token.isBlank()) ? properties.indexToken() : token;
        this.client = builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeaders(h -> h.setBearerAuth(authToken))
                .build();
        this.rankPath = (rankPath == null || rankPath.isBlank()) ? "/internal/experience/rank" : rankPath;
        this.breaker = breaker;
        this.inFlight = new Semaphore(Math.max(1, maxConcurrency));
    }

    @Override
    public Map<String, Double> rank(String query, List<Candidate> candidates, String traceId) {
        String cleanQuery = truncate(query, MAX_TEXT_CHARS);
        if (cleanQuery.isBlank() || candidates == null || candidates.isEmpty()) {
            return Map.of();
        }
        if (!inFlight.tryAcquire()) {
            // Do not trip the downstream circuit due to local backpressure; simply fall back to Dice cleanly.
            return Map.of();
        }
        var permit = breaker.tryAcquire();
        if (permit == null) {
            inFlight.release();
            return Map.of();
        }
        try {
            Set<String> allowedIds = new HashSet<>();
            List<Map<String, String>> sanitized = candidates.stream()
                    .filter(c -> c != null && c.id() != null && !c.id().isBlank() && c.text() != null && !c.text().isBlank())
                    .limit(MAX_CANDIDATES)
                    .map(c -> {
                        allowedIds.add(c.id());
                        return Map.of("id", c.id(), "text", truncate(c.text(), MAX_TEXT_CHARS));
                    })
                    .toList();
            if (sanitized.isEmpty()) {
                breaker.success(permit);
                return Map.of();
            }

            Map<String, Object> payload = Map.of("query", cleanQuery, "candidates", sanitized);
            var request = client.post().uri(rankPath).body(payload);
            if (traceId != null && !traceId.isBlank()) {
                request.header("X-Trace-Id", traceId);
            }
            JsonNode root = request.retrieve().body(JsonNode.class);
            if (root == null || !root.isObject()) {
                breaker.failure(permit);
                return Map.of();
            }
            JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            JsonNode scoresNode = data.path("scores");
            if (!scoresNode.isArray() || scoresNode.isEmpty()) {
                breaker.success(permit);
                return Map.of();
            }
            Map<String, Double> result = new HashMap<>();
            for (JsonNode entry : scoresNode) {
                if (!entry.isObject()) {
                    continue;
                }
                String id = entry.path("id").asText("");
                JsonNode scoreNode = entry.get("score");
                if (!allowedIds.contains(id) || scoreNode == null || !scoreNode.isNumber()) {
                    continue;
                }
                double s = scoreNode.asDouble();
                if (!Double.isFinite(s)) {
                    continue;
                }
                result.put(id, Math.max(-1.0, Math.min(1.0, s)));
            }
            breaker.success(permit);
            return result.isEmpty() ? Map.of() : Map.copyOf(result);
        } catch (RuntimeException ex) {
            breaker.failure(permit);
            return Map.of();
        } finally {
            inFlight.release();
        }
    }

    static String truncate(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        String trimmed = value.strip();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars);
    }
}
