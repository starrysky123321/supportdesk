package com.enterprisesupport.knowledge.domain.ticket.port;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Transactional outbox for asynchronous per-case experience vector indexing and invalidation.
 * Never persists fault text or solution steps; carries only ticket reference IDs and monotonic versions.
 */
@Repository
public class ExperienceOutbox {
    private final JdbcClient db;

    public ExperienceOutbox(JdbcClient db) {
        this.db = db;
    }

    public record Message(
            long id,
            Long ticketId,
            int businessVersion,
            int solutionRevision,
            String operation,
            String traceId,
            int dispatchAttempt) {
    }

    public record Stats(long pending, long deadLettered) {
    }

    public void enqueueUpsert(Long ticketId, int businessVersion, int solutionRevision, String traceId) {
        enqueue(ticketId, businessVersion, solutionRevision, "UPSERT", traceId);
    }

    public void enqueueDelete(Long ticketId, int businessVersion, int solutionRevision, String traceId) {
        enqueue(ticketId, businessVersion, solutionRevision, "DELETE", traceId);
    }

    private void enqueue(Long ticketId, int businessVersion, int solutionRevision, String operation, String traceId) {
        if (ticketId == null) {
            return;
        }
        String sanitizedTrace = traceId == null || traceId.isBlank()
                ? null
                : (traceId.length() <= 64 ? traceId.strip() : traceId.strip().substring(0, 64));
        db.sql("""
                INSERT INTO knowledge_backend.experience_index_outbox
                    (ticket_id, business_version, solution_revision, operation, trace_id, available_at)
                VALUES (:ticketId, :businessVersion, :solutionRevision, :operation, :traceId, now())
                """)
                .param("ticketId", ticketId)
                .param("businessVersion", businessVersion)
                .param("solutionRevision", solutionRevision)
                .param("operation", operation)
                .param("traceId", sanitizedTrace)
                .update();
    }

    public List<Message> claimBatch(int limit) {
        int clamped = Math.max(1, Math.min(128, limit));
        return db.sql("""
                WITH ready AS (
                    SELECT id FROM knowledge_backend.experience_index_outbox
                    WHERE dead_lettered_at IS NULL
                      AND available_at <= now()
                      AND (lease_until IS NULL OR lease_until <= now())
                    ORDER BY available_at, id
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE knowledge_backend.experience_index_outbox events
                SET lease_until = now() + interval '2 minutes',
                    dispatch_attempt = events.dispatch_attempt + 1
                FROM ready
                WHERE events.id = ready.id
                RETURNING events.id,
                          events.ticket_id,
                          events.business_version,
                          events.solution_revision,
                          events.operation,
                          events.trace_id,
                          events.dispatch_attempt
                """)
                .param("limit", clamped)
                .query(Message.class)
                .list();
    }

    public void acknowledge(Message message) {
        db.sql("""
                DELETE FROM knowledge_backend.experience_index_outbox
                WHERE id = :id AND dispatch_attempt = :attempt
                """)
                .param("id", message.id())
                .param("attempt", message.dispatchAttempt())
                .update();
    }

    public void defer(Message message, String error) {
        int delaySeconds = 1 << Math.min(5, Math.max(0, message.dispatchAttempt() - 1));
        db.sql("""
                UPDATE knowledge_backend.experience_index_outbox
                SET lease_until = NULL,
                    available_at = now() + make_interval(secs => :delay),
                    last_error = :error
                WHERE id = :id AND dispatch_attempt = :attempt
                """)
                .param("id", message.id())
                .param("attempt", message.dispatchAttempt())
                .param("delay", delaySeconds)
                .param("error", truncateError(error))
                .update();
    }

    public void markDeadLetter(Message message, String error) {
        db.sql("""
                UPDATE knowledge_backend.experience_index_outbox
                SET lease_until = NULL,
                    dead_lettered_at = now(),
                    last_error = :error
                WHERE id = :id AND dispatch_attempt = :attempt
                """)
                .param("id", message.id())
                .param("attempt", message.dispatchAttempt())
                .param("error", truncateError(error))
                .update();
    }

    public int backfillEffectiveCases(String traceId) {
        String sanitizedTrace = traceId == null || traceId.isBlank()
                ? "backfill"
                : (traceId.length() <= 64 ? traceId.strip() : traceId.strip().substring(0, 64));
        return db.sql("""
                INSERT INTO knowledge_backend.experience_index_outbox
                    (ticket_id, business_version, solution_revision, operation, trace_id, available_at)
                SELECT st.id, st.version, st.solution_revision, 'UPSERT', :traceId, now()
                FROM knowledge_backend.support_tickets st
                WHERE st.status IN ('RESOLVED', 'CLOSED')
                  AND st.feedback = 'EFFECTIVE'
                  AND st.product IS NOT NULL
                  AND st.product_version IS NOT NULL
                  AND st.solution IS NOT NULL
                  AND length(trim(st.solution)) > 0
                  AND NOT EXISTS (
                      SELECT 1 FROM knowledge_backend.experience_index_outbox eo
                      WHERE eo.ticket_id = st.id
                        AND eo.business_version = st.version
                        AND eo.operation = 'UPSERT'
                        AND eo.dead_lettered_at IS NULL
                  )
                ORDER BY st.id
                """)
                .param("traceId", sanitizedTrace)
                .update();
    }

    public Stats stats() {
        long pending = db.sql("""
                SELECT COUNT(*) FROM knowledge_backend.experience_index_outbox
                WHERE dead_lettered_at IS NULL
                """).query(Long.class).single();
        long dead = db.sql("""
                SELECT COUNT(*) FROM knowledge_backend.experience_index_outbox
                WHERE dead_lettered_at IS NOT NULL
                """).query(Long.class).single();
        return new Stats(pending, dead);
    }

    public boolean hasPendingUpsertsForScope(String workspaceId, String product, String productVersion) {
        if (workspaceId == null || product == null || productVersion == null) {
            return false;
        }
        return Boolean.TRUE.equals(db.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM knowledge_backend.experience_index_outbox eo
                    JOIN knowledge_backend.support_tickets st ON st.id = eo.ticket_id
                    WHERE eo.dead_lettered_at IS NULL
                      AND eo.operation = 'UPSERT'
                      AND st.workspace_id = :ws
                      AND st.product = :prod
                      AND st.product_version = :ver
                      AND st.feedback = 'EFFECTIVE'
                      AND st.status IN ('RESOLVED', 'CLOSED')
                )
                """)
                .param("ws", workspaceId)
                .param("prod", product)
                .param("ver", productVersion)
                .query(Boolean.class)
                .single());
    }

    private static String truncateError(String error) {
        if (error == null || error.isBlank()) {
            return "unknown error";
        }
        String trimmed = error.strip();
        return trimmed.length() <= 480 ? trimmed : trimmed.substring(0, 480);
    }
}
