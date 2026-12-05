-- Session 09: durable S5 Webhook inbox and explicit S2/S5 saga lifecycle.
-- This migration is additive to the already merged S4/Saga foundation.

CREATE TABLE IF NOT EXISTS processed_events (
    consumer_name VARCHAR(32) NOT NULL,
    event_id UUID NOT NULL,
    transfer_id UUID NOT NULL REFERENCES transfers(id) ON DELETE RESTRICT,
    payload_hash CHAR(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_name, event_id)
);
CREATE INDEX IF NOT EXISTS idx_processed_events_transfer_time
    ON processed_events (transfer_id, processed_at DESC);

CREATE OR REPLACE FUNCTION reject_processed_event_mutation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'processed_events is append-only; UPDATE/DELETE is forbidden'
        USING ERRCODE = '55000';
END;
$$;
DROP TRIGGER IF EXISTS trg_processed_events_immutable ON processed_events;
CREATE TRIGGER trg_processed_events_immutable
    BEFORE UPDATE OR DELETE ON processed_events
    FOR EACH ROW EXECUTE FUNCTION reject_processed_event_mutation();

-- These states separate the command lifecycle from confirmed ledger effects:
-- HOLDING = HoldFunds is durably queued; FUNDS_RESERVED = S2 returned HELD;
-- CLEARING = S5 accepted; SETTLED is written only after S2 capture confirmation.
ALTER TABLE transfers DROP CONSTRAINT IF EXISTS ck_transfers_status;
ALTER TABLE transfers ADD CONSTRAINT ck_transfers_status CHECK (status IN (
    'PENDING','RISK_CHECKING','RISK_APPROVED','RISK_REJECTED','RISK_MANUAL_REVIEW',
    'HOLDING','HOLD_FAILED','FUNDS_RESERVED','CLEARING','EXECUTING','COMPENSATING',
    'SETTLED','FAILED','REVERSED'
));

CREATE OR REPLACE FUNCTION enforce_transfer_status_transition()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status = OLD.status THEN
        RETURN NEW;
    END IF;
    IF NOT (
        (OLD.status = 'PENDING' AND NEW.status IN ('RISK_CHECKING','FAILED'))
        OR (OLD.status = 'RISK_CHECKING' AND NEW.status IN
            ('RISK_APPROVED','RISK_REJECTED','RISK_MANUAL_REVIEW','FAILED'))
        OR (OLD.status = 'RISK_MANUAL_REVIEW' AND NEW.status IN ('RISK_APPROVED','RISK_REJECTED','FAILED'))
        OR (OLD.status = 'RISK_APPROVED' AND NEW.status IN ('HOLDING','FAILED'))
        OR (OLD.status = 'HOLDING' AND NEW.status IN
            ('HOLD_FAILED','FUNDS_RESERVED','EXECUTING','SETTLED','FAILED','COMPENSATING'))
        OR (OLD.status = 'HOLD_FAILED' AND NEW.status IN ('HOLDING','FAILED'))
        OR (OLD.status = 'FUNDS_RESERVED' AND NEW.status IN
            ('CLEARING','EXECUTING','SETTLED','FAILED','COMPENSATING'))
        OR (OLD.status = 'CLEARING' AND NEW.status IN ('SETTLED','COMPENSATING'))
        OR (OLD.status = 'EXECUTING' AND NEW.status IN ('SETTLED','FAILED','COMPENSATING'))
        OR (OLD.status = 'COMPENSATING' AND NEW.status IN ('FAILED','REVERSED'))
        OR (OLD.status = 'SETTLED' AND NEW.status = 'REVERSED')
    ) THEN
        RAISE EXCEPTION 'Invalid transfer status transition: % -> %', OLD.status, NEW.status
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE transfer_events DROP CONSTRAINT IF EXISTS ck_transfer_events_type;
ALTER TABLE transfer_events ADD CONSTRAINT ck_transfer_events_type CHECK (event_type IN (
    'CREATED','RISK_ASSESSMENT_REQUESTED','AUTHORIZATION_CHECKED','RISK_ASSESSED',
    'RISK_REVIEW_DECISION_RECEIVED','RISK_REVIEW_DECISION_LATE','RISK_REVIEW_DECISION_CONFLICT',
    'COMPENSATION_STUCK','FUNDS_HOLD_REQUESTED','FUNDS_HELD',
    'FUNDS_CAPTURE_REQUESTED','FUNDS_CAPTURED','FUNDS_RELEASE_REQUESTED','FUNDS_RELEASED',
    'S2_RESULT_UNKNOWN','S5_RESULT_RECEIVED','S5_RESULT_IGNORED','TRANSFER_EXECUTION_REQUESTED',
    'TRANSFER_EXECUTED','TRANSFER_SETTLED','TRANSFER_FAILED','TRANSFER_REVERSED'
));
