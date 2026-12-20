#!/usr/bin/env bash
# Run a k6 scenario multiple times and print medians. Local performance environment only.
set -u -o pipefail
export MSYS_NO_PATHCONV=1
compose=(docker compose -f docker-compose.yml -f docker-compose.perf.yml --profile perf)
script=${1:?usage: bash perf/run.sh <script> [N] -e KEY=VALUE ...}
shift
runs=1
if [[ ${1:-} =~ ^[0-9]+$ ]]; then runs=$1; shift; fi
if ((runs<1)); then echo 'runs must be >= 1' >&2; exit 2; fi
mkdir -p perf/results
lines=(); failed=0
for ((i=1;i<=runs;i++)); do
  echo "=== run $i of $runs: $script"
  status=0
  out=$("${compose[@]}" run --rm k6 run --quiet "$@" "$script" 2>&1) || status=$?
  printf '%s\n' "$out" | grep -v '^  RESULT ' || true
  line=$(printf '%s\n' "$out" | sed -n 's/^  RESULT //p' | tail -n 1)
  if [[ -z "$line" ]]; then echo "No k6 result for run $i (exit=$status)" >&2; failed=1
  else lines+=("$line"); ((status!=0)) && failed=1; fi
  ((i<runs)) && sleep 10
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
