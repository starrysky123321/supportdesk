ALTER TABLE knowledge_backend.support_tickets
    ADD COLUMN product varchar(80),
    ADD COLUMN product_version varchar(80),
    ADD COLUMN clarification_rounds integer NOT NULL DEFAULT 0 CHECK (clarification_rounds BETWEEN 0 AND 2),
    ADD COLUMN feedback varchar(16) CHECK (feedback IN ('TRIED','EFFECTIVE','INEFFECTIVE')),
    ADD COLUMN solution varchar(600),
    ADD CONSTRAINT verified_solution CHECK (feedback IS DISTINCT FROM 'EFFECTIVE' OR
        (status IN ('RESOLVED','CLOSED') AND product IS NOT NULL AND product_version IS NOT NULL
         AND solution IS NOT NULL AND length(trim(solution)) > 0));
CREATE INDEX tickets_verified_cases ON knowledge_backend.support_tickets
    (workspace_id, product, product_version, updated_at DESC) WHERE feedback = 'EFFECTIVE';
