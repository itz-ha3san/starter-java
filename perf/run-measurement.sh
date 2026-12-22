#!/usr/bin/env bash
# Reproducible local Session 11 measurement. This destroys/reseeds the local S3 transfers table.
set -Eeuo pipefail
export MSYS_NO_PATHCONV=1

name=${1:?Usage: CONFIRM_DISPOSABLE_DB=YES bash perf/run-measurement.sh <baseline|after>}
if [[ ! "$name" =~ ^[a-zA-Z0-9_-]+$ ]]; then
  echo "Run name may contain only letters, digits, '_' and '-'." >&2
  exit 2
fi
if [[ "${CONFIRM_DISPOSABLE_DB:-}" != "YES" ]]; then
  echo "Refusing to run: this script truncates the local transfers table." >&2
  echo "Set CONFIRM_DISPOSABLE_DB=YES only after verifying the selected Compose DB is disposable." >&2
  exit 2
fi
command -v docker >/dev/null || { echo "Docker CLI is required." >&2; exit 2; }
command -v curl >/dev/null || { echo "curl is required." >&2; exit 2; }
source "$(dirname "$0")/lib/readiness.sh"

rate=${RATE:-20}
runs=${RUNS:-3}
p95_ms=${P95_MS:-800}
warmup=${WARMUP:-30s}
duration=${DURATION:-3m}
token=${TOKEN:-s11-local-customer-token}
base_url=${BASE_URL:-http://perf-proxy/api/v1}
jfr_delay=${JFR_DELAY:-45s}
jfr_duration=${JFR_DURATION:-15m}
jfr_wait_timeout=${JFR_WAIT_TIMEOUT_SECONDS:-900}
capture_jfr=${CAPTURE_JFR:-1}
compose=(docker compose -f docker-compose.yml -f docker-compose.perf.yml --profile perf)

if [[ ! "$rate" =~ ^[1-9][0-9]*$ || ! "$runs" =~ ^[1-9][0-9]*$ || ! "$p95_ms" =~ ^[1-9][0-9]*$ ]]; then
  echo "RATE, RUNS and P95_MS must be positive integers." >&2
  exit 2
fi

mkdir -p docs/perf perf/results perf/data
export JAVA_TOOL_OPTIONS=""
if [[ "$capture_jfr" == "1" ]]; then
  # The 15-minute default covers all three 30s warm-up + 3m measured runs.
  # The recording starts after JVM startup and is copied only after it has been finalized.
  export JAVA_TOOL_OPTIONS="-XX:StartFlightRecording=delay=${jfr_delay},duration=${jfr_duration},filename=/tmp/s3-session11.jfr,settings=profile,dumponexit=true"
fi

"${compose[@]}" config --quiet

# Start missing services and rebuild changed images, but preserve healthy running
# containers. In particular, do not bounce PostgreSQL/Kafka between baseline and
# after measurements: Kafka metadata and the disposable DB should remain stable.
echo "Starting or reusing the local performance stack (no unconditional recreation)..."
# Remember app container IDs. Nginx resolves upstream service names when it starts,
# so refresh only the proxy if Compose replaces either application container.
previous_app_id="$(docker inspect --format '{{.Id}}' s3-app 2>/dev/null || true)"
previous_app_2_id="$(docker inspect --format '{{.Id}}' s3-app-2 2>/dev/null || true)"
previous_proxy_id="$("${compose[@]}" ps -q perf-proxy 2>/dev/null || true)"
"${compose[@]}" up -d --build \
  db kafka app app-2 neighbours perf-proxy prometheus grafana

proxy_refresh=0
current_app_id="$(docker inspect --format '{{.Id}}' s3-app 2>/dev/null || true)"
current_app_2_id="$(docker inspect --format '{{.Id}}' s3-app-2 2>/dev/null || true)"
current_proxy_id="$("${compose[@]}" ps -q perf-proxy 2>/dev/null || true)"
if [[ "$previous_app_id" != "$current_app_id" || "$previous_app_2_id" != "$current_app_2_id" ]]; then
  # A proxy created/recreated by this Compose up already resolved current app DNS.
  # Refresh it only when it pre-existed and Compose left that exact proxy container running.
  if [[ -n "$previous_proxy_id" && "$previous_proxy_id" == "$current_proxy_id" ]]; then
    proxy_refresh=1
  fi
fi

# A reused application container may still have an unfinished JFR recording from
# an earlier/aborted measurement. Restart reused replicas exactly once for a fresh
# recording; replicas recreated by this Compose up already have fresh JVM/JFR state.
# Never restart PostgreSQL, Kafka, the neighbour stub or monitoring for JFR.
if [[ "$capture_jfr" == "1" ]]; then
  for entry in "s3-app:app:$previous_app_id:$current_app_id" \
               "s3-app-2:app-2:$previous_app_2_id:$current_app_2_id"; do
    container=${entry%%:*}
    rest=${entry#*:}
    service=${rest%%:*}
    rest=${rest#*:}
    previous_id=${rest%%:*}
    current_id=${rest##*:}
    if [[ -n "$current_id" && "$previous_id" == "$current_id" ]]; then
      echo "Reused $container; restarting only $service to discard any stale/unfinished JFR and start a fresh profile."
      "${compose[@]}" up -d --no-deps --force-recreate "$service"
      proxy_refresh=1
    fi
  done
fi

if [[ "$proxy_refresh" == "1" ]]; then
  echo "An S3 replica was replaced; refreshing only the Nginx performance proxy to resolve current Compose IPs."
  "${compose[@]}" up -d --no-deps --force-recreate perf-proxy
fi

startup_timeout=${STARTUP_TIMEOUT_SECONDS:-300}
startup_poll=${STARTUP_POLL_SECONDS:-2}
if [[ ! "$startup_timeout" =~ ^[1-9][0-9]*$ || ! "$startup_poll" =~ ^[1-9][0-9]*$ ]]; then
  echo "STARTUP_TIMEOUT_SECONDS and STARTUP_POLL_SECONDS must be positive integers." >&2
  exit 2
fi
perf_wait_for_stack "$startup_timeout" "$startup_poll" "${compose[@]}"

echo "Starting $runs identical $name run(s): RATE=$rate RPS, WARMUP=$warmup, DURATION=$duration, P95_MS=$p95_ms."
set +e
RUN_NAME="$name" EXPECTED_ROWS=500000 EXPECTED_ACCOUNT_NUMBERS=1000 \
  bash perf/run.sh k6/post.js "$runs" \
    -e NAME="$name" \
    -e BASE_URL="$base_url" \
    -e PATH_TEMPLATE=/transfers \
    -e BODY=../data/body.json \
    -e IDS=../data/ids.txt \
    -e RATE="$rate" \
    -e P95_MS="$p95_ms" \
    -e TOKEN="$token" \
    -e WARMUP="$warmup" \
    -e DURATION="$duration"
run_status=$?
set -e

if ((run_status == 20)); then
  echo "Dataset preparation failed before k6 started; skipping JFR polling and post-run diagnostics." >&2
  exit "$run_status"
fi

# perf/run.sh captures counters after each run's asynchronous outbox work drains.
# Keep the traditional summary path as an alias for the final run, not a lifetime total.
last_run_stats="docs/perf/neighbour-stats-$name-run-$runs.json"
if [[ -s "$last_run_stats" ]]; then
  cp "$last_run_stats" "docs/perf/neighbour-stats-$name.json"
  test -s "docs/perf/neighbour-stats-$name.json"
elif ((run_status == 0)); then
  echo "Missing per-run neighbour statistics despite a successful load run: $last_run_stats" >&2
  exit 1
else
  echo "WARNING: final per-run neighbour statistics are unavailable; preserving JFR and PostgreSQL diagnostics for the failed load/outbox run." >&2
fi

if [[ "$capture_jfr" == "1" ]]; then
  for entry in "s3-app:app-1" "s3-app-2:app-2"; do
    container=${entry%%:*}
    replica=${entry##*:}
    echo "Waiting for the $replica JFR recording to finish (timeout: ${jfr_wait_timeout}s)..."
    ready_jfr=0
    elapsed=0
    while ((elapsed<jfr_wait_timeout)); do
      if docker exec "$container" test -s /tmp/s3-session11.jfr >/dev/null 2>&1; then
        ready_jfr=1
        break
      fi
      sleep 2
      elapsed=$((elapsed+2))
    done
    if [[ "$ready_jfr" != "1" ]]; then
      echo "JFR recording for $replica was not finalized within ${jfr_wait_timeout}s." >&2
      docker logs --tail 100 "$container" >&2 || true
      exit 1
    fi
    docker cp "$container:/tmp/s3-session11.jfr" "docs/perf/profile-$name-$replica.jfr"
    test -s "docs/perf/profile-$name-$replica.jfr"
  done
fi

bash perf/collect-diagnostics.sh "$name"
echo "Measurement artifacts are under perf/results/ and docs/perf/."
echo "Open Grafana at http://localhost:3001 and save the dashboard screenshot as docs/perf/dashboard-$name.png."
exit "$run_status"
