-- S4 REST/manual-review persistence additions and Saga foundation.
-- Safe for existing installations already at V1/V2; all DDL is additive/idempotent.

ALTER TABLE transfers
    ADD COLUMN IF NOT EXISTS owner_id UUID,
    ADD COLUMN IF NOT EXISTS risk_decision_id UUID,
    ADD COLUMN IF NOT EXISTS review_reason VARCHAR(512),
    ADD COLUMN IF NOT EXISTS review_deadline_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS failure_reason VARCHAR(512);

CREATE INDEX IF NOT EXISTS idx_transfers_owner_history
    ON transfers (owner_id, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_transfers_review_deadline
    ON transfers (review_deadline_at, id)
    WHERE status = 'RISK_MANUAL_REVIEW';

-- The risk-assessment id and the original decision are immutable inputs to
-- the human-review callback. Final human decisions are appended separately.
ALTER TABLE transfers DROP CONSTRAINT IF EXISTS ck_transfers_risk_decision;
ALTER TABLE transfers ADD CONSTRAINT ck_transfers_risk_decision
    CHECK (risk_decision IS NULL OR risk_decision IN (
        'APPROVE','REVIEW','REJECT',
        -- Legacy Kafka values remain readable during the staged cut-over.
        'APPROVED','REJECTED','MANUAL_REVIEW'
    ));

-- S4's first-contract does not expose a risk score. Therefore a decision may
-- legitimately have a NULL score; retain the numeric range check when present.
ALTER TABLE transfers DROP CONSTRAINT IF EXISTS ck_transfers_risk_fields_consistent;
ALTER TABLE transfers ADD CONSTRAINT ck_transfers_risk_score_range
    CHECK (risk_score IS NULL OR risk_score BETWEEN 0 AND 100);

CREATE TABLE IF NOT EXISTS review_decisions (
    delivery_id UUID PRIMARY KEY,
    decision_id UUID NOT NULL,
    transaction_id UUID NOT NULL REFERENCES transfers(id) ON DELETE RESTRICT,
    decision VARCHAR(16) NOT NULL CHECK (decision IN ('APPROVE','REJECT')),
    evaluated_at TIMESTAMPTZ NOT NULL,
    reasons JSONB NOT NULL CHECK (jsonb_typeof(reasons) = 'array'),
    payload_hash CHAR(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    application_status VARCHAR(16) NOT NULL CHECK (
        application_status IN ('APPLIED','LATE','CONFLICT')
    ),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Multiple delivery receipts may refer to the same S4 decision_id (e.g. a
-- conflicting/redelivered callback), but only one APPLIED record is allowed
-- for a given decision and transfer.
CREATE UNIQUE INDEX IF NOT EXISTS uq_review_decisions_applied_decision
    ON review_decisions (decision_id)
    WHERE application_status = 'APPLIED';

-- At most one final human decision may be applied to a transfer.
CREATE UNIQUE INDEX IF NOT EXISTS uq_review_decisions_applied_transfer
    ON review_decisions (transaction_id)
    WHERE application_status = 'APPLIED';
CREATE INDEX IF NOT EXISTS idx_review_decisions_transaction_time
    ON review_decisions (transaction_id, received_at DESC);
CREATE INDEX IF NOT EXISTS idx_review_decisions_decision_id
    ON review_decisions (decision_id, received_at ASC);

CREATE OR REPLACE FUNCTION reject_review_decision_mutation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'review_decisions is append-only; UPDATE/DELETE is forbidden'
        USING ERRCODE = '55000';
END;
$$;
DROP TRIGGER IF EXISTS trg_review_decisions_immutable ON review_decisions;
CREATE TRIGGER trg_review_decisions_immutable
    BEFORE UPDATE OR DELETE ON review_decisions
    FOR EACH ROW EXECUTE FUNCTION reject_review_decision_mutation();

-- Saga step ledger shared by the scheduled driver and result consumers.
CREATE TABLE IF NOT EXISTS saga_steps (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL REFERENCES transfers(id) ON DELETE RESTRICT,
    step VARCHAR(64) NOT NULL,
    operation_id UUID NOT NULL UNIQUE,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING','DISPATCHED','APPLIED','REJECTED','UNKNOWN','COMPENSATING','FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    command_payload JSONB,
    result_payload JSONB,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error VARCHAR(2000),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_saga_steps_transfer_step UNIQUE (transfer_id, step)
);
CREATE INDEX IF NOT EXISTS idx_saga_steps_ready
    ON saga_steps (status, next_attempt_at, created_at, id)
    WHERE status IN ('PENDING','UNKNOWN','COMPENSATING');
CREATE INDEX IF NOT EXISTS idx_saga_steps_transfer
    ON saga_steps (transfer_id, created_at, id);

CREATE OR REPLACE FUNCTION set_saga_step_updated_at()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.updated_at = clock_timestamp();
    RETURN NEW;
END;
$$;
DROP TRIGGER IF EXISTS trg_saga_steps_updated_at ON saga_steps;
CREATE TRIGGER trg_saga_steps_updated_at
    BEFORE UPDATE ON saga_steps
    FOR EACH ROW EXECUTE FUNCTION set_saga_step_updated_at();

-- Owner identity may be populated once during creation but never reassigned.
CREATE OR REPLACE FUNCTION protect_transfer_immutable_fields()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.source_account_number IS DISTINCT FROM OLD.source_account_number
       OR NEW.dest_account_number IS DISTINCT FROM OLD.dest_account_number
       OR NEW.dest_iban IS DISTINCT FROM OLD.dest_iban
       OR NEW.source_account_id IS DISTINCT FROM OLD.source_account_id
       OR NEW.dest_account_id IS DISTINCT FROM OLD.dest_account_id
       OR NEW.amount IS DISTINCT FROM OLD.amount
       OR NEW.currency IS DISTINCT FROM OLD.currency
       OR NEW.is_internal IS DISTINCT FROM OLD.is_internal
       OR NEW.description IS DISTINCT FROM OLD.description
       OR NEW.idempotency_key IS DISTINCT FROM OLD.idempotency_key
       OR NEW.correlation_id IS DISTINCT FROM OLD.correlation_id
       OR NEW.request_hash IS DISTINCT FROM OLD.request_hash
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'Transfer intent fields are immutable'
            USING ERRCODE = '55000';
    END IF;
    IF OLD.owner_id IS NOT NULL AND NEW.owner_id IS DISTINCT FROM OLD.owner_id THEN
        RAISE EXCEPTION 'Transfer owner_id is immutable once assigned'
            USING ERRCODE = '55000';
    END IF;
    IF OLD.risk_decision IS NOT NULL
       AND (NEW.risk_decision IS DISTINCT FROM OLD.risk_decision
            OR NEW.risk_score IS DISTINCT FROM OLD.risk_score
            OR NEW.risk_decision_id IS DISTINCT FROM OLD.risk_decision_id) THEN
        RAISE EXCEPTION 'Initial risk decision is immutable once recorded'
            USING ERRCODE = '55000';
    END IF;
    IF OLD.external_reference IS NOT NULL
       AND NEW.external_reference IS DISTINCT FROM OLD.external_reference THEN
        RAISE EXCEPTION 'External reference is immutable once recorded'
            USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;

-- Extend the status constraint and transition graph for compensating workflow.
ALTER TABLE transfers DROP CONSTRAINT IF EXISTS ck_transfers_status;
ALTER TABLE transfers ADD CONSTRAINT ck_transfers_status CHECK (status IN (
    'PENDING','RISK_CHECKING','RISK_APPROVED','RISK_REJECTED','RISK_MANUAL_REVIEW',
    'HOLDING','HOLD_FAILED','EXECUTING','COMPENSATING',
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
        OR (OLD.status = 'HOLDING' AND NEW.status IN ('HOLD_FAILED','EXECUTING','SETTLED','FAILED','COMPENSATING'))
        OR (OLD.status = 'HOLD_FAILED' AND NEW.status IN ('HOLDING','FAILED'))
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
    'COMPENSATION_STUCK','FUNDS_HELD','FUNDS_CAPTURED','FUNDS_RELEASED',
    'TRANSFER_EXECUTED','TRANSFER_SETTLED','TRANSFER_FAILED','TRANSFER_REVERSED'
));

