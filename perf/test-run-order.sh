#!/usr/bin/env bash
set -euo pipefail
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
run_script="$script_dir/run.sh"

validate_line="$(grep -nF 'validate_seed || fail_dataset_setup' "$run_script" | cut -d: -f1)"
reset_line="$(grep -nF 'SELECT pg_stat_statements_reset();' "$run_script" | cut -d: -f1)"
if [[ -z "$validate_line" || -z "$reset_line" ]]; then
  echo "Could not locate seed validation or PostgreSQL stats reset in perf/run.sh." >&2
  exit 1
fi
if ((validate_line >= reset_line)); then
  echo "pg_stat_statements_reset must run after validate_seed to exclude preflight SQL." >&2
  exit 1
fi
echo "PASS: PostgreSQL statement statistics are reset after seed validation and before k6."
