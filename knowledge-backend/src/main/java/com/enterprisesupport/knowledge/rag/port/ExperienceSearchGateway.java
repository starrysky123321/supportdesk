package com.enterprisesupport.knowledge.rag.port;

import java.util.List;

/**
 * Gateway for persistent experience vector indexing (/internal/experience/index)
 * and full-recall scoped vector search (/internal/experience/search).
 */
public interface ExperienceSearchGateway {

    record SearchHit(Long ticketId, int solutionRevision, double similarity) {
    }

    record SearchResult(boolean available, String model, List<SearchHit> hits) {
        public static SearchResult unavailable() {
            return new SearchResult(false, null, List.of());
        }
    }

    record IndexCommand(
            Long ticketId,
            String workspaceId,
            String product,
            String productVersion,
            int businessVersion,
            int solutionRevision,
            String operation,
            String text) {
    }

    record IndexResult(String status, boolean applied, int businessVersion, String model) {
    }

    public static sealed class SyncException extends RuntimeException permits NonRetryableSyncException {
        private final boolean retryable;
        private final int status;

        public SyncException(String message, int status, boolean retryable) {
            super(message);
            this.status = status;
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }

        public int status() {
            return status;
        }
    }

    public static final class NonRetryableSyncException extends SyncException {
        public NonRetryableSyncException(String message, int status) {
            super(message, status, false);
        }
    }

    SearchResult search(
            String workspaceId,
            String product,
            String productVersion,
            Long excludeTicketId,
            String queryText,
            int topK,
            String traceId);

    IndexResult index(IndexCommand command, String traceId);
}
