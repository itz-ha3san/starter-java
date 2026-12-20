#!/usr/bin/env bash
# Collect S3-specific PostgreSQL evidence after a local benchmark run.
# Run only against the disposable Compose DB created by docker-compose.perf.yml.
set -Eeuo pipefail
name=${1:?Usage: CONFIRM_DISPOSABLE_DB=YES bash perf/collect-diagnostics.sh <baseline|after>}
if [[ ! "$name" =~ ^[a-zA-Z0-9_-]+$ ]]; then
  echo "Run name may contain only letters, digits, '_' and '-'." >&2
  exit 2
fi
if [[ "${CONFIRM_DISPOSABLE_DB:-}" != "YES" ]]; then
  echo "Refusing to query a database without CONFIRM_DISPOSABLE_DB=YES." >&2
  exit 2
fi
compose=(docker compose -f docker-compose.yml -f docker-compose.perf.yml --profile perf)
mkdir -p docs/perf
psql() {
  "${compose[@]}" exec -T db sh -lc 'psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB"'
}

# Capture the top five from pg_stat_statements before running any diagnostic SQL.
psql <<'SQL' > "docs/perf/pg-stat-statements-$name.txt"
SELECT calls,
       round(total_exec_time::numeric, 2) AS total_ms,
       round(mean_exec_time::numeric, 3) AS mean_ms,
       rows,
       left(regexp_replace(query, '\s+', ' ', 'g'), 240) AS query
FROM pg_stat_statements
ORDER BY total_exec_time DESC
LIMIT 5;
SQL

# The current POST path includes this idempotency-key lookup. Preserve all three
# executions and their final plan/buffer statistics; replace only if live stats show
# another query is the real database hot path.
{
  for repetition in 1 2 3; do
    echo "-- EXPLAIN repetition $repetition"
    psql <<'SQL'
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, source_account_number, dest_account_number, dest_iban,
       source_account_id, dest_account_id, amount, currency, status,
       is_internal, description, idempotency_key, correlation_id,
       risk_decision, risk_score, external_reference,
       request_hash, created_at, updated_at, version,
       owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason
FROM transfers
WHERE idempotency_key = 's11-explain-miss-not-present';
SQL
  done
} > "docs/perf/explain-$name.txt"

psql <<'SQL' > "docs/perf/pg-activity-$name.txt"
SELECT state, wait_event_type, wait_event, count(*) AS sessions
FROM pg_stat_activity
WHERE datname = current_database()
GROUP BY state, wait_event_type, wait_event
ORDER BY sessions DESC;
SQL

psql <<'SQL' > "docs/perf/index-usage-$name.txt"
SELECT relname AS table_name, indexrelname AS index_name, idx_scan,
       pg_size_pretty(pg_relation_size(indexrelid)) AS index_size
FROM pg_stat_user_indexes
WHERE relname = 'transfers'
ORDER BY idx_scan ASC;
SQL

echo "PostgreSQL evidence written under docs/perf/."
