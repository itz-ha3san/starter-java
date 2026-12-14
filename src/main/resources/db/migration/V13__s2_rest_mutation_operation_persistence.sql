-- Durable idempotency identity and result for S2 REST mutations after Hold.
-- HOLD continues to use s2_hold_operations; this table owns CAPTURE/RELEASE/REVERSE.
CREATE TABLE IF NOT EXISTS s2_rest_operations (
    operation_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    transfer_id UUID NOT NULL REFERENCES transfers(id) ON DELETE RESTRICT,
    correlation_id UUID NOT NULL,
    operation VARCHAR(16) NOT NULL
        CHECK (operation IN ('CAPTURE', 'RELEASE', 'REVERSE')),
    idempotency_key VARCHAR(128) NOT NULL
        CHECK (length(btrim(idempotency_key)) BETWEEN 1 AND 128),
    resource_id UUID NOT NULL,
    request_body TEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'UNKNOWN', 'APPLIED', 'REJECTED')),
    result_resource_id UUID,
    response_body TEXT,
    last_error VARCHAR(1000),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s2_rest_operation_transfer UNIQUE (transfer_id, operation),
    CONSTRAINT uq_s2_rest_operation_key UNIQUE (operation, idempotency_key),
    CONSTRAINT ck_s2_rest_operation_applied_has_result
        CHECK (status <> 'APPLIED' OR (result_resource_id IS NOT NULL AND response_body IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_s2_rest_operations_recovery
    ON s2_rest_operations (status, updated_at)
    WHERE status IN ('PENDING', 'UNKNOWN');
