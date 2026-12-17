package com.enterprisesupport.knowledge.rag.port;
public record RagSuggestionResult(
        Status status,
        String answer,
        String citationsJson,
        long latencyMs,
        String degradedReason,
        String failureReason,
        int retrievalAttempts,
        String refinedQuery) {
    public enum Status { READY, DEGRADED, NO_EVIDENCE, CONFLICT }
    public RagSuggestionResult(Status status, String answer, String citationsJson, long latencyMs, String degradedReason) {
        this(status, answer, citationsJson, latencyMs, degradedReason, null, 1, null);
    }
    public static RagSuggestionResult degraded(String reason, long latencyMs) {
        return new RagSuggestionResult(Status.DEGRADED, null, null, latencyMs, reason, null, 0, null);
    }
    public static RagSuggestionResult conflict(String notice, String failureReason, int attempts, String refinedQuery, long latencyMs) {
        return new RagSuggestionResult(Status.CONFLICT, notice, null, latencyMs, null, failureReason, attempts, refinedQuery);
    }
}
