-- Durable, bounded discovery of S6-owned reversals through S2's read-only transfer inquiry.
-- This queue never authorizes or dispatches a financial mutation.
CREATE TABLE s2_transfer_reconciliation_queue (
    transfer_id UUID PRIMARY KEY REFERENCES transfers(id) ON DELETE RESTRICT,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    last_observed_state VARCHAR(16),
    last_observed_at TIMESTAMPTZ,
    last_error_code VARCHAR(64),
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_s2_transfer_reconciliation_lease_pair
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX idx_s2_transfer_reconciliation_due
    ON s2_transfer_reconciliation_queue (next_attempt_at, transfer_id);

-- Existing settled transfers are eligible for reconciliation after rollout.
INSERT INTO s2_transfer_reconciliation_queue (transfer_id, next_attempt_at)
SELECT id, now()
  FROM transfers
 WHERE status = 'SETTLED'
ON CONFLICT (transfer_id) DO NOTHING;

-- Queue each future SETTLED transition in the same PostgreSQL transaction as the Saga state change.
CREATE OR REPLACE FUNCTION enqueue_s2_transfer_reconciliation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status = 'SETTLED' AND OLD.status IS DISTINCT FROM NEW.status THEN
        INSERT INTO s2_transfer_reconciliation_queue (transfer_id, next_attempt_at)
        VALUES (NEW.id, now())
        ON CONFLICT (transfer_id) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_enqueue_s2_transfer_reconciliation ON transfers;
CREATE TRIGGER trg_enqueue_s2_transfer_reconciliation
    AFTER UPDATE OF status ON transfers
    FOR EACH ROW EXECUTE FUNCTION enqueue_s2_transfer_reconciliation();
