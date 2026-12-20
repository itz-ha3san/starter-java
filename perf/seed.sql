-- Session 11 main 500k seed. Disposable local Compose database ONLY.
-- Exactly 500,000 historical internal transfers across exactly 1,000 account numbers.
-- Uses S3's real transfers schema (V1 + owner_id from V6), not the generic exercise schema.
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
SELECT setseed(0.42);
BEGIN;
TRUNCATE TABLE transfers CASCADE;
WITH source_rows AS (
    -- Generate g as BIGINT so every expression below is evaluated as BIGINT (not INT4).
    SELECT g,
           ((g - 1) % 1000 + 1) AS account_no,
           (g % 1000 + 1) AS dest_account_no,
           TIMESTAMPTZ '2026-01-01 00:00:00+00'
             + (((g * 7919) % 5184000000)::bigint * interval '1 millisecond') AS created_ts
      FROM generate_series(1::bigint, 500000::bigint) AS series(g)
)
INSERT INTO transfers (
    id, source_account_number, dest_account_number, dest_iban,
    source_account_id, dest_account_id, amount, currency, status, is_internal,
    description, idempotency_key, correlation_id, request_hash,
    risk_decision, risk_score, external_reference, version,
    created_at, updated_at, owner_id, risk_decision_id, review_reason,
    review_deadline_at, failure_reason
)
SELECT ('30000000-0000-7000-8000-' || lpad(g::text, 12, '0'))::uuid,
       lpad((1000000000 + account_no)::text, 10, '0'),
       lpad((1000000000 + dest_account_no)::text, 10, '0'),
       NULL,
       ('00000000-0000-7000-8000-' || lpad(account_no::text, 12, '0'))::uuid,
       ('00000000-0000-7000-8000-' || lpad(dest_account_no::text, 12, '0'))::uuid,
       ((g * 7919) % 900000000 + 100000)::bigint,
       'IRR', 'SETTLED', TRUE,
       'Session 11 deterministic historical performance fixture',
       's11-seed-' || g::text,
       ('10000000-0000-7000-8000-' || lpad(g::text, 12, '0'))::uuid,
       NULL, NULL, NULL, NULL, 0,
       created_ts, created_ts,
       ('20000000-0000-7000-8000-' || lpad(account_no::text, 12, '0'))::uuid,
       NULL, NULL, NULL, NULL
  FROM source_rows;
ANALYZE transfers;
ANALYZE transfer_events;
ANALYZE outbox_messages;
COMMIT;

-- Create k6 IDs from the generated account numbers:
-- psql -At -c "SELECT DISTINCT source_account_number FROM transfers ORDER BY 1" > perf/data/ids.txt
