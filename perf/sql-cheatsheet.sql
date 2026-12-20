-- Session 11: S3-specific PostgreSQL evidence. Run ONLY against disposable local Compose DB.
-- pg_stat_statements is preloaded by docker-compose.perf.yml and created by perf/seed.sql.

-- 1) Refresh planner statistics after the bulk seed.
ANALYZE transfers;

-- 2) Reset statement counters immediately before k6.
SELECT pg_stat_statements_reset();

-- 3) After the run: five statements with the largest cumulative execution time.
SELECT calls,
       round(total_exec_time::numeric, 2) AS total_ms,
       round(mean_exec_time::numeric, 3) AS mean_ms,
       rows,
       left(regexp_replace(query, '\\s+', ' ', 'g'), 180) AS query
FROM pg_stat_statements
ORDER BY total_exec_time DESC
LIMIT 5;

-- 4) The POST path calls TransferRepository.findByIdempotencyKey(...).
--    This is the same SELECT shape; choose a fresh literal key to test the miss path.
--    Run it three times and save the final EXPLAIN (ANALYZE, BUFFERS) output.
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, source_account_number, dest_account_number, dest_iban,
       source_account_id, dest_account_id, amount, currency, status,
       is_internal, description, idempotency_key, correlation_id,
       risk_decision, risk_score, external_reference,
       request_hash, created_at, updated_at, version,
       owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason
FROM transfers
WHERE idempotency_key = 's11-explain-miss-not-present';

-- 5) Inspect database waits while k6 is running.
SELECT state, wait_event_type, wait_event, count(*) AS sessions
FROM pg_stat_activity
WHERE datname = current_database()
GROUP BY state, wait_event_type, wait_event
ORDER BY sessions DESC;

-- 6) Table and index sizes; record the cost of any proposed new index.
SELECT c.relname, pg_size_pretty(pg_total_relation_size(c.oid)) AS total_size
FROM pg_class c
WHERE c.relname IN ('transfers', 'uq_transfers_idempotency_key')
ORDER BY pg_total_relation_size(c.oid) DESC;

-- 7) Indexes used after a measured run.
SELECT relname AS table_name, indexrelname AS index_name, idx_scan,
       pg_size_pretty(pg_relation_size(indexrelid)) AS index_size
FROM pg_stat_user_indexes
WHERE relname = 'transfers'
ORDER BY idx_scan ASC;

-- Do not create indexes or change pool/transaction boundaries based on this template alone.
-- The final EXPLAIN/Profile must come from the measured hot path.
