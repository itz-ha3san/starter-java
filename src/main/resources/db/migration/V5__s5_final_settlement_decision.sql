-- Session 09: a transfer can trigger at most one external settlement effect.
-- S5 may redeliver or deliver contradictory/out-of-order results with different
-- event IDs. The first valid final decision is immutable so S3 never queues both
-- CaptureFunds and ReleaseFunds for the same transfer.
CREATE TABLE IF NOT EXISTS s5_final_decisions (
    transfer_id UUID PRIMARY KEY REFERENCES transfers(id) ON DELETE RESTRICT,
    decision VARCHAR(8) NOT NULL CHECK (decision IN ('SETTLED','FAILED')),
    event_id UUID NOT NULL UNIQUE,
    payload_hash CHAR(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    decided_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE OR REPLACE FUNCTION reject_s5_final_decision_mutation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 's5_final_decisions is append-only; UPDATE/DELETE is forbidden'
        USING ERRCODE = '55000';
END;
$$;

DROP TRIGGER IF EXISTS trg_s5_final_decisions_immutable ON s5_final_decisions;
CREATE TRIGGER trg_s5_final_decisions_immutable
    BEFORE UPDATE OR DELETE ON s5_final_decisions
    FOR EACH ROW EXECUTE FUNCTION reject_s5_final_decision_mutation();
