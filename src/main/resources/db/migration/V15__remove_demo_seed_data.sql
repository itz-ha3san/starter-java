-- Removes the demo/neighbor seed rows originally inserted by V2__seed_neighbor_data.sql
-- so staging and production databases do not contain synthetic transfers (issue #26 / PR #22 feedback).
-- Preserves V2's Flyway checksum for existing databases.
-- Immutability/no-delete triggers are temporarily disabled only for these exact 4 seed IDs
-- within this atomic Flyway transaction and immediately re-enabled.

ALTER TABLE transfer_events DISABLE TRIGGER trg_transfer_events_immutable;
ALTER TABLE idempotency_responses DISABLE TRIGGER trg_idempotency_responses_immutable;
ALTER TABLE review_decisions DISABLE TRIGGER trg_review_decisions_immutable;
ALTER TABLE processed_events DISABLE TRIGGER trg_processed_events_immutable;
ALTER TABLE s5_final_decisions DISABLE TRIGGER trg_s5_final_decisions_immutable;
ALTER TABLE transfers DISABLE TRIGGER trg_transfers_no_delete;

DELETE FROM s5_inquiry_attempts WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM s5_inquiry_tracking WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM s5_final_decisions WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM s2_result_inbox WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM s2_rest_operations WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM s2_hold_operations WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM s2_transfer_transport WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM review_decisions WHERE transaction_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM saga_steps WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM processed_events WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM processed_messages WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM outbox_messages WHERE aggregate_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM idempotency_responses WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM transfer_events WHERE transfer_id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);
DELETE FROM transfers WHERE id IN (
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13',
    '0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14'
);

ALTER TABLE transfer_events ENABLE TRIGGER trg_transfer_events_immutable;
ALTER TABLE idempotency_responses ENABLE TRIGGER trg_idempotency_responses_immutable;
ALTER TABLE review_decisions ENABLE TRIGGER trg_review_decisions_immutable;
ALTER TABLE processed_events ENABLE TRIGGER trg_processed_events_immutable;
ALTER TABLE s5_final_decisions ENABLE TRIGGER trg_s5_final_decisions_immutable;
ALTER TABLE transfers ENABLE TRIGGER trg_transfers_no_delete;
