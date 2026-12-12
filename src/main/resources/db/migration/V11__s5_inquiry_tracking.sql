
-- KAN-36: durable S5 inquiry polling and per-attempt correlation.
-- Each deliberate inquiry gets a fresh operation_id and message_id.
-- Unresolved outcomes never authorize a financial state transition.

CREATE TABLE s5_inquiry_tracking (
    transfer_id UUID PRIMARY KEY
        REFERENCES transfers(id) ON DELETE RESTRICT,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'COMPLETED', 'ESCALATED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deadline_at TIMESTAMPTZ NOT NULL,
    next_attempt_at TIMESTAMPTZ,
    last_snapshot_at TIMESTAMPTZ,
    escalated_at TIMESTAMPTZ,
    escalation_reason VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
        CHECK (
         (status = 'ACTIVE' AND next_attempt_at IS NOT NULL
             AND escalated_at IS NULL)
             OR
         (status = 'COMPLETED' AND next_attempt_at IS NULL
             AND escalated_at IS NULL)
             OR
         (status = 'ESCALATED' AND next_attempt_at IS NULL
             AND escalated_at IS NOT NULL)
         )
);

CREATE INDEX idx_s5_inquiry_tracking_due
    ON s5_inquiry_tracking (next_attempt_at, transfer_id)
    WHERE status = 'ACTIVE';

CREATE TABLE s5_inquiry_attempts (
     operation_id UUID PRIMARY KEY,
     message_id UUID NOT NULL UNIQUE,
     transfer_id UUID NOT NULL
         REFERENCES transfers(id) ON DELETE RESTRICT,
     attempt_no INTEGER NOT NULL CHECK (attempt_no BETWEEN 1 AND 20),
     command_payload JSONB NOT NULL,
     status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
         CHECK (status IN ('PENDING', 'REPLIED')),
     result_message_id UUID UNIQUE,
     result_payload JSONB,
     created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
     responded_at TIMESTAMPTZ,
     CONSTRAINT uq_s5_inquiry_attempt_number
         UNIQUE (transfer_id, attempt_no),
     CHECK (
         (status = 'PENDING' AND result_message_id IS NULL
             AND result_payload IS NULL AND responded_at IS NULL)
             OR
         (status = 'REPLIED' AND result_message_id IS NOT NULL
             AND result_payload IS NOT NULL AND responded_at IS NOT NULL)
         )
);

CREATE INDEX idx_s5_inquiry_attempts_transfer
    ON s5_inquiry_attempts (transfer_id, attempt_no DESC);

CREATE OR REPLACE FUNCTION set_s5_inquiry_tracking_updated_at()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.updated_at = clock_timestamp();
RETURN NEW;
END;
$$;

CREATE TRIGGER trg_s5_inquiry_tracking_updated_at
    BEFORE UPDATE ON s5_inquiry_tracking
    FOR EACH ROW EXECUTE FUNCTION set_s5_inquiry_tracking_updated_at();

ALTER TABLE transfer_events
DROP CONSTRAINT IF EXISTS ck_transfer_events_type;

ALTER TABLE transfer_events
    ADD CONSTRAINT ck_transfer_events_type CHECK (event_type IN (
    'CREATED','RISK_ASSESSMENT_REQUESTED','AUTHORIZATION_CHECKED','RISK_ASSESSED',
    'RISK_ASSESSMENT_TIMEOUT','RISK_REVIEW_EXPIRED',
    'RISK_REVIEW_DECISION_RECEIVED','RISK_REVIEW_DECISION_LATE',
    'RISK_REVIEW_DECISION_CONFLICT','S1_TRANSFER_REVALIDATION_REJECTED',
    'COMPENSATION_STUCK','FUNDS_HOLD_REQUESTED','FUNDS_HELD',
    'FUNDS_CAPTURE_REQUESTED','FUNDS_CAPTURED','FUNDS_RELEASE_REQUESTED',
    'FUNDS_RELEASED','S2_RESULT_UNKNOWN','S5_RESULT_RECEIVED',
    'S5_RESULT_IGNORED','S5_INQUIRY_ESCALATED',
    'TRANSFER_EXECUTION_REQUESTED','TRANSFER_EXECUTED',
    'TRANSFER_SETTLED','TRANSFER_FAILED','TRANSFER_REVERSED'
));
