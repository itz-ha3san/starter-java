-- Bug #1: operate on canonical Sheba/IBAN identifiers instead of separate
-- caller-supplied account numbers that S1 does not own or validate.
-- Additive/relaxing migration so existing historical rows remain valid.

ALTER TABLE transfers ADD COLUMN IF NOT EXISTS source_sheba VARCHAR(26);
ALTER TABLE transfers ADD COLUMN IF NOT EXISTS destination_sheba VARCHAR(26);

ALTER TABLE transfers ALTER COLUMN source_account_number DROP NOT NULL;

ALTER TABLE transfers DROP CONSTRAINT IF EXISTS ck_transfers_source_account;
ALTER TABLE transfers DROP CONSTRAINT IF EXISTS ck_transfers_exactly_one_destination;
ALTER TABLE transfers DROP CONSTRAINT IF EXISTS ck_transfers_destination_matches_type;

ALTER TABLE transfers ADD CONSTRAINT ck_transfers_source_sheba
    CHECK (source_sheba IS NULL OR source_sheba ~ '^IR[0-9]{24}$');

ALTER TABLE transfers ADD CONSTRAINT ck_transfers_destination_sheba
    CHECK (destination_sheba IS NULL OR destination_sheba ~ '^IR[0-9]{24}$');

ALTER TABLE transfers ADD CONSTRAINT ck_transfers_exactly_one_destination
    CHECK (
        (is_internal = TRUE AND dest_iban IS NULL
            AND (destination_sheba IS NOT NULL OR dest_account_number IS NOT NULL))
        OR
        (is_internal = FALSE AND dest_iban IS NOT NULL
            AND destination_sheba IS NULL
            AND dest_account_number IS NULL
            AND dest_iban ~ '^IR[0-9]{24}$')
    );

CREATE OR REPLACE FUNCTION protect_transfer_immutable_fields()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.source_account_number IS DISTINCT FROM OLD.source_account_number
       OR NEW.dest_account_number IS DISTINCT FROM OLD.dest_account_number
       OR NEW.source_sheba IS DISTINCT FROM OLD.source_sheba
       OR NEW.destination_sheba IS DISTINCT FROM OLD.destination_sheba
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
       OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.owner_id IS DISTINCT FROM OLD.owner_id THEN
        RAISE EXCEPTION 'Transfer intent and owner identity are immutable after insert'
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
