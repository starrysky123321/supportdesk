ALTER TABLE knowledge_backend.support_tickets
    ADD COLUMN root_cause VARCHAR(600);

CREATE TABLE knowledge_backend.ticket_case_feedback (
    id BIGSERIAL PRIMARY KEY,
    target_ticket_id BIGINT NOT NULL REFERENCES knowledge_backend.support_tickets(id) ON DELETE CASCADE,
    source_ticket_id BIGINT NOT NULL REFERENCES knowledge_backend.support_tickets(id) ON DELETE CASCADE,
    account_id UUID NOT NULL,
    helpful BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_case_feedback_actor UNIQUE (target_ticket_id, source_ticket_id, account_id),
    CONSTRAINT chk_case_feedback_distinct CHECK (target_ticket_id <> source_ticket_id)
);

CREATE INDEX idx_case_feedback_source_actor
    ON knowledge_backend.ticket_case_feedback (source_ticket_id, account_id, updated_at DESC);

CREATE INDEX idx_case_feedback_target
    ON knowledge_backend.ticket_case_feedback (target_ticket_id);
