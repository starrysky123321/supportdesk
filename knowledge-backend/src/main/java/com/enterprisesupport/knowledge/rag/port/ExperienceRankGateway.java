package com.enterprisesupport.knowledge.rag.port;

import java.util.List;
import java.util.Map;

public interface ExperienceRankGateway {
    record Candidate(String id, String text) {
    }

    /**
     * Ranks up to 100 authorized historical candidates semantically.
     * Returns an empty map on unavailability/503/timeout/empty scores so the caller can fall back to Dice.
     */
    Map<String, Double> rank(String query, List<Candidate> candidates, String traceId);
}
