-- Keep earlier reviews for audit, but never transfer them to a replacement solution.
ALTER TABLE knowledge_backend.support_tickets ADD COLUMN solution_revision INTEGER NOT NULL DEFAULT 0;
ALTER TABLE knowledge_backend.ticket_case_feedback
    ADD COLUMN solution_revision INTEGER NOT NULL DEFAULT 0,
    DROP CONSTRAINT uq_case_feedback_actor,
    ADD CONSTRAINT uq_case_feedback_revision UNIQUE
        (target_ticket_id, source_ticket_id, solution_revision, account_id);
