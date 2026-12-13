-- Durable request identity and result for the S2 REST Hold contract.
-- The exact request body is stored as text so every retry sends identical bytes.
CREATE TABLE IF NOT EXISTS s2_hold_operations (
    transfer_id UUID PRIMARY KEY REFERENCES transfers(id) ON DELETE RESTRICT,
    idempotency_key VARCHAR(128) NOT NULL UNIQUE
        CHECK (length(btrim(idempotency_key)) BETWEEN 1 AND 128),
    request_body TEXT NOT NULL CHECK (length(request_body) > 0),
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING','UNKNOWN','APPLIED','REJECTED')),
    hold_id UUID UNIQUE,
    response_body TEXT,
    last_error VARCHAR(1000),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_s2_hold_applied_has_reference
        CHECK (status <> 'APPLIED' OR (hold_id IS NOT NULL AND response_body IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_s2_hold_operations_recovery
    ON s2_hold_operations (status, updated_at)
    WHERE status IN ('PENDING','UNKNOWN');
