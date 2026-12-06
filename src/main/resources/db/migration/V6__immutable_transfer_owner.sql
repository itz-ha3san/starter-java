-- KAN-92: owner identity is part of the transfer's immutable creation record.
-- Legacy transfers may retain owner_id=NULL; new owner-aware creation paths must
-- provide the owner_id in the INSERT rather than assigning it afterwards.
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
