-- Removes the demo/neighbor seed rows originally inserted by V2__seed_neighbor_data.sql
-- so staging and production databases do not contain synthetic transfers (issue #26 / PR #22 feedback).
-- Preserves V2's Flyway checksum for existing databases.

DELETE FROM transfer_events
WHERE id IN (
    '11111111-0000-4000-8000-000000000001',
    '11111111-0000-4000-8000-000000000002',
    '11111111-0000-4000-8000-000000000003',
    '11111111-0000-4000-8000-000000000004'
);

DELETE FROM transfers
WHERE idempotency_key IN (
    'seed-internal-001',
    'seed-external-001',
    'seed-rejected-001',
    'seed-pending-001'
);
