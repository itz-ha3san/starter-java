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

rate=${RATE:-20}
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

if [[ ! "$rate" =~ ^[1-9][0-9]*$ || ! "$p95_ms" =~ ^[1-9][0-9]*$ ]]; then
  echo "RATE and P95_MS must be positive integers." >&2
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
"${compose[@]}" up -d --build --force-recreate \
  db kafka kafka-init app app-2 neighbours perf-proxy prometheus grafana

ready=0
for attempt in $(seq 1 120); do
  if curl --connect-timeout 2 -fsS http://localhost:8083/health >/dev/null \
      && curl --connect-timeout 2 -fsS http://localhost:8083/ready >/dev/null \
      && curl --connect-timeout 2 -fsS http://localhost:8085/health >/dev/null \
      && curl --connect-timeout 2 -fsS http://localhost:8085/ready >/dev/null \
      && curl --connect-timeout 2 -fsS http://localhost:9090/-/healthy >/dev/null \
      && curl --connect-timeout 2 -fsS http://localhost:3001/api/health | grep -F '"database":"ok"' >/dev/null; then
    targets="$(curl --connect-timeout 2 -fsS 'http://localhost:9090/api/v1/targets?state=active')" || targets=""
    healthy_targets="$( { printf '%s' "$targets" | grep -o '"health":"up"' || true; } | wc -l | tr -d ' ')"
    if [[ "$healthy_targets" == "2" ]]; then
      ready=1
      break
    fi
  fi
  echo "Waiting for both S3 replicas and the observability stack ($attempt/120)..."
  sleep 2
done
if [[ "$ready" != "1" ]]; then
  "${compose[@]}" ps
  "${compose[@]}" logs --no-color app app-2 prometheus grafana
  exit 1
fi

echo "Starting three identical $name runs: RATE=$rate RPS, WARMUP=$warmup, DURATION=$duration, P95_MS=$p95_ms."
set +e
EXPECTED_ROWS=500000 EXPECTED_ACCOUNT_NUMBERS=1000 \
  bash perf/run.sh k6/post.js 3 \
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

# perf/run.sh waits until every asynchronous outbox item is published before returning.
curl --connect-timeout 2 -fsS http://localhost:9000/stub/stats > "docs/perf/neighbour-stats-$name.json"
test -s "docs/perf/neighbour-stats-$name.json"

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
