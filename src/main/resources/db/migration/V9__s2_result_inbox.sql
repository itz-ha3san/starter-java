-- Dedicated S2 result inbox binds a delivery ID to its operation, transfer and payload.
-- Reuse of a message_id with different contents is a protocol conflict, not a duplicate.
CREATE TABLE IF NOT EXISTS s2_result_inbox (
    message_id UUID PRIMARY KEY,
    operation_id UUID NOT NULL REFERENCES saga_steps(operation_id) ON DELETE RESTRICT,
    transfer_id UUID NOT NULL REFERENCES transfers(id) ON DELETE RESTRICT,
    payload_hash CHAR(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_s2_result_inbox_operation
    ON s2_result_inbox (operation_id, received_at DESC);
