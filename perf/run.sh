#!/usr/bin/env bash
# Run a k6 scenario multiple times with the same seeded DB snapshot before each run.
# Local performance environment only; never point this script at a shared/production DB.
set -u -o pipefail
export MSYS_NO_PATHCONV=1
compose=(docker compose -f docker-compose.yml -f docker-compose.perf.yml --profile perf)
script=${1:?usage: bash perf/run.sh <script> [N] -e KEY=VALUE ...}
shift
runs=1
if [[ ${1:-} =~ ^[0-9]+$ ]]; then runs=$1; shift; fi
if ((runs<1)); then echo 'runs must be >= 1' >&2; exit 2; fi
mkdir -p perf/results perf/data
# k6 runs as a non-root UID and writes into the bind-mounted results directory.
chmod 0777 perf/results
seed_file=${SEED_FILE:-perf/seed.sql}
ids_file=${IDS_FILE:-perf/data/ids.txt}
reseed=${RESEED_EACH_RUN:-1}
lines=(); failed=0
for ((i=1;i<=runs;i++)); do
  if [[ "$reseed" == "1" ]]; then
    echo "=== restoring deterministic dataset before run $i/$runs: $seed_file"
    "${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB"' < "$seed_file" || exit $?
    "${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -At -c "SELECT DISTINCT source_account_number FROM transfers ORDER BY 1"' > "$ids_file" || exit $?
    "${compose[@]}" exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB" -c "SELECT pg_stat_statements_reset();"' >/dev/null || exit $?
  elif [[ ! -s "$ids_file" ]]; then
    echo "IDS file $ids_file is missing; run the seed or set RESEED_EACH_RUN=1." >&2
    exit 2
  fi
  echo "=== run $i of $runs: $script"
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
