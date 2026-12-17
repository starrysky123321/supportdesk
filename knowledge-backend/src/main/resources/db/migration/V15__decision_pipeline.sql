ALTER TABLE knowledge_backend.support_tickets
    ADD COLUMN IF NOT EXISTS manual_escalated BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS escalation_reason VARCHAR(64),
    ADD COLUMN IF NOT EXISTS rag_failure_reason VARCHAR(64);
