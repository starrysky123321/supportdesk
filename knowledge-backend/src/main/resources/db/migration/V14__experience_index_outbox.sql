CREATE TABLE knowledge_backend.experience_index_outbox (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ticket_id bigint NOT NULL REFERENCES knowledge_backend.support_tickets(id) ON DELETE CASCADE,
    business_version integer NOT NULL,
    solution_revision integer NOT NULL DEFAULT 0,
    operation varchar(16) NOT NULL CHECK (operation IN ('UPSERT', 'DELETE')),
    trace_id varchar(64),
    available_at timestamptz NOT NULL DEFAULT now(),
    lease_until timestamptz,
    dispatch_attempt integer NOT NULL DEFAULT 0,
    last_error varchar(500),
    dead_lettered_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX idx_experience_outbox_schedule
    ON knowledge_backend.experience_index_outbox (available_at, id)
    WHERE dead_lettered_at IS NULL;

CREATE INDEX idx_experience_outbox_ticket
    ON knowledge_backend.experience_index_outbox (ticket_id, business_version DESC, id DESC);
