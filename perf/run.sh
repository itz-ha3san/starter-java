#!/usr/bin/env bash
# Run a k6 scenario multiple times with the same seeded DB snapshot before each run.
# Local performance environment only; never point this script at a shared/production DB.
set -u -o pipefail
export MSYS_NO_PATHCONV=1
compose=(docker compose -f docker-compose.yml -f docker-compose.perf.yml --profile perf)
script=${1:?usage: bash perf/run.sh <script> [N] -e KEY=VALUE ...}
shift
run_name=${RUN_NAME:-$(basename "$script" .js)}
command -v curl >/dev/null || { echo "curl is required to collect per-run neighbour statistics." >&2; exit 2; }
runs=1
if [[ ${1:-} =~ ^[0-9]+$ ]]; then runs=$1; shift; fi
if ((runs<1)); then echo 'runs must be >= 1' >&2; exit 2; fi
mkdir -p perf/results perf/data docs/perf
# k6 runs as a non-root UID and writes into the bind-mounted results directory.
chmod 0777 perf/results
seed_file=${SEED_FILE:-perf/seed.sql}
ids_file=${IDS_FILE:-perf/data/ids.txt}
reseed=${RESEED_EACH_RUN:-1}
lines=(); failed=0
load_started=0
fail_dataset_setup() {
  echo "$1" >&2
  if ((load_started == 0)); then
    # The caller uses 20 to skip JFR waits when no load test ever started.
    exit 20
  fi
  exit 1
}
expected_rows=${EXPECTED_ROWS:-500000}
expected_accounts=${EXPECTED_ACCOUNT_NUMBERS:-1000}
validate_seed() {
  local actual_rows actual_accounts self_transfers
  actual_rows=$("${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -At -c "SELECT COUNT(*) FROM transfers"') || return 1
  actual_accounts=$("${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -At -c "SELECT COUNT(*) FROM (SELECT source_account_number AS account_number FROM transfers UNION SELECT dest_account_number FROM transfers) AS accounts"') || return 1
  self_transfers=$("${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -At -c "SELECT COUNT(*) FROM transfers WHERE source_account_number = dest_account_number"') || return 1
  if [[ "$actual_rows" != "$expected_rows" || "$actual_accounts" != "$expected_accounts" || "$self_transfers" != "0" ]]; then
    echo "Seed validation failed: rows=$actual_rows (expected $expected_rows), distinct_accounts=$actual_accounts (expected $expected_accounts), self_transfers=$self_transfers (expected 0)." >&2
    return 1
  fi
  echo "Seed validated: $actual_rows transfers across $actual_accounts distinct accounts; no self-transfers."
}
wait_for_outbox_drain() {
  local timeout=${OUTBOX_DRAIN_TIMEOUT_SECONDS:-180}
  local elapsed=0 pending
  while ((elapsed<timeout)); do
    pending=$("${compose[@]}" exec -T db sh -lc \
      'psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -At' \
      < perf/outbox-pending.sql) || {
        echo "Could not read the transactional outbox state." >&2
        return 1
      }
    if [[ "$pending" == "0" ]]; then
      echo "Outbox drained: no PENDING/PROCESSING messages remain."
      return 0
    fi
    echo "Waiting for asynchronous outbox dispatch: $pending pending/processing messages (${elapsed}s/${timeout}s)."
    sleep 2
    elapsed=$((elapsed+2))
  done
  echo "Timed out waiting for outbox drain; remaining messages:" >&2
  "${compose[@]}" exec -T db sh -lc 'psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB"' < perf/outbox-breakdown.sql >&2 || true
  return 1
}
for ((i=1;i<=runs;i++)); do
  if [[ "$reseed" == "1" ]]; then
    echo "=== restoring deterministic dataset before run $i/$runs: $seed_file"
    if ! "${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB"' < "$seed_file"; then
      fail_dataset_setup "Dataset seed failed before the next k6 iteration."
    fi
    if ! "${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -At -c "SELECT DISTINCT source_account_number FROM transfers ORDER BY 1"' > "$ids_file"; then
      fail_dataset_setup "Could not generate the k6 account ID fixture; no valid run can start."
    fi
  elif [[ ! -s "$ids_file" ]]; then
    fail_dataset_setup "IDS file $ids_file is missing; run the seed or set RESEED_EACH_RUN=1."
  fi
  validate_seed || fail_dataset_setup "Seed validation failed; refusing to run k6 against an invalid dataset."
  # Exclude seed validation/preflight SQL from the measured pg_stat_statements snapshot.
  if ! "${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -c "SELECT pg_stat_statements_reset();"' >/dev/null; then
    fail_dataset_setup "Could not reset PostgreSQL statement statistics before the run."
  fi
  # Reset counters and the local S4 idempotency cache only after the previous
  # run's outbox was drained; this makes neighbour statistics specific to run i.
  # A 409 means a dispatcher still has an S4 request in flight; retry briefly
  # instead of failing the whole measurement setup.
  reset_ok=0
  for attempt in 1 2 3 4 5; do
    if curl --noproxy '*' --connect-timeout 2 --max-time 5 -fsS -X POST http://localhost:9000/stub/stats/reset >/dev/null; then
      reset_ok=1
      break
    fi
    echo "Waiting for local neighbour stub to finish in-flight work before run $i ($attempt/5)."
    sleep 1
  done
  if [[ "$reset_ok" != "1" ]]; then
    fail_dataset_setup "Could not reset the local neighbour stub before run $i."
  fi
  echo "=== run $i of $runs: $script"
  load_started=1
  status=0
  out=$("${compose[@]}" run --rm k6 run --quiet "$@" "$script" 2>&1) || status=$?
  printf '%s\n' "$out" | grep -v '^  RESULT ' || true
  line=$(printf '%s\n' "$out" | sed -n 's/^  RESULT //p' | tail -n 1)
  if [[ -z "$line" ]]; then
    echo "No k6 result for run $i (exit=$status)" >&2
    failed=1
  else
    lines+=("$line")
    ((status!=0)) && failed=1
  fi
  # The HTTP 201 response precedes asynchronous S4/Kafka outbox delivery.
  # Do not TRUNCATE/reseed the database for the next run until the prior
  # run's durable outbound work has finished.
  if ! wait_for_outbox_drain; then
    echo "Stopping before the next database reset because asynchronous outbox work is still pending." >&2
    failure_stats_file="docs/perf/neighbour-stats-$run_name-run-$i-at-drain-timeout.json"
    if curl --noproxy '*' --connect-timeout 2 --max-time 10 -fsS http://localhost:9000/stub/stats > "$failure_stats_file"; then
      echo "Captured partial neighbour counters for drain-timeout diagnosis: $failure_stats_file"
    else
      rm -f "$failure_stats_file"
      echo "Could not capture neighbour counters after the outbox drain timeout." >&2
    fi
    exit 1
  fi
  stats_file="docs/perf/neighbour-stats-${run_name}-run-${i}.json"
  mkdir -p docs/perf
  if ! curl --noproxy '*' --connect-timeout 2 --max-time 10 -fsS http://localhost:9000/stub/stats > "$stats_file"; then
    echo "Could not capture neighbour stub counters for run $i." >&2
    exit 1
  fi
  test -s "$stats_file" || { echo "Neighbour statistics file is empty: $stats_file" >&2; exit 1; }
  echo "Run-local neighbour counters saved to $stats_file"
  if ((i<runs)); then sleep "${INTER_RUN_PAUSE_SECONDS:-10}"; fi
done
(("${#lines[@]}">0)) || { echo 'No valid summaries' >&2; exit 1; }
if (("${#lines[@]}">1)); then
  echo "=== median of ${#lines[@]} runs"
  for key in p50_ms p95_ms p99_ms throughput_rps error_rate dropped_iterations; do
    vals=$(printf '%s\n' "${lines[@]}" | grep -o "\"$key\":[0-9.]*" | cut -d: -f2 | sort -n) || true
    [[ -z "$vals" ]] && continue
    n=$(printf '%s\n' "$vals" | wc -l); middle=$(((n+1)/2))
    echo "  $key: $(printf '%s\n' "$vals" | sed -n "${middle}p") (runs: $(echo "$vals" | tr '\n' ' '))"
  done
fi
exit "$failed"
