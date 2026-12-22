#!/usr/bin/env bash
# Shared readiness probes for the local Session 11 performance stack.
# Source this file from a Bash script; it does not start containers by itself.

perf_readiness_failures=()
PERF_HTTP_STATUS=""
PERF_HTTP_BODY=""

perf_http_get() {
  local label="$1"
  local url="$2"
  local response
  local marker=$'\n__PERF_HTTP_STATUS__'

  if ! response="$(curl --noproxy '*' \
      --connect-timeout "${PERF_CURL_CONNECT_TIMEOUT_SECONDS:-2}" \
      --max-time "${PERF_CURL_MAX_TIME_SECONDS:-6}" \
      -sS -w $'\n__PERF_HTTP_STATUS__%{http_code}' "$url" 2>&1)"; then
    response="$(printf '%s' "$response" | tr '\r\n' '  ' | cut -c1-180)"
    perf_readiness_failures+=("$label: transport error: ${response:-curl failed}")
    return 1
  fi

  if [[ "$response" != *"$marker"* ]]; then
    perf_readiness_failures+=("$label: response did not include an HTTP status")
    return 1
  fi

  PERF_HTTP_STATUS="${response##*"$marker"}"
  PERF_HTTP_BODY="${response%"$marker"*}"
  return 0
}

perf_http_expect() {
  local label="$1"
  local url="$2"
  local expected_body_regex="$3"
  local compact_body

  perf_http_get "$label" "$url" || return 1

  compact_body="$(printf '%s' "$PERF_HTTP_BODY" | tr '\r\n' '  ' | cut -c1-180)"
  if [[ "$PERF_HTTP_STATUS" != "200" ]]; then
    perf_readiness_failures+=("$label: HTTP $PERF_HTTP_STATUS; body=${compact_body:-<empty>}")
    return 1
  fi

  if ! grep -Eq -- "$expected_body_regex" <<<"$PERF_HTTP_BODY"; then
    perf_readiness_failures+=("$label: unexpected HTTP 200 body=${compact_body:-<empty>}")
    return 1
  fi
  return 0
}

perf_probe_prometheus_targets() {
  local targets
  local up_count

  perf_http_get "Prometheus targets" "http://127.0.0.1:9090/api/v1/targets?state=active" || return 1

  if [[ "$PERF_HTTP_STATUS" != "200" ]]; then
    perf_readiness_failures+=("Prometheus targets: HTTP $PERF_HTTP_STATUS")
    return 1
  fi

  targets="$PERF_HTTP_BODY"
  if ! grep -Eq '"status"[[:space:]]*:[[:space:]]*"success"' <<<"$targets"; then
    perf_readiness_failures+=("Prometheus targets: API did not report success")
    return 1
  fi

  up_count="$( { printf '%s' "$targets" | grep -oE '"health"[[:space:]]*:[[:space:]]*"up"' || true; } | wc -l | tr -d '[:space:]')"
  if [[ "$up_count" != "2" ]]; then
    perf_readiness_failures+=("Prometheus targets: expected 2 healthy S3 targets, found $up_count")
    return 1
  fi
  return 0
}

perf_probe_kafka_group() {
  local -a compose=("$@")
  local output
  local group="s3-payment-service"
  local min_members=${KAFKA_GROUP_MIN_MEMBERS:-4}

  if [[ ! "$min_members" =~ ^[1-9][0-9]*$ ]]; then
    perf_readiness_failures+=("Kafka consumer group minimum member count is invalid: $min_members")
    return 1
  fi

  if ! output="$("${compose[@]}" exec -T kafka \
      /opt/kafka/bin/kafka-consumer-groups.sh \
      --bootstrap-server kafka:29092 \
      --describe --group "$group" --state 2>&1)"; then
    output="$(printf '%s' "$output" | tr '\r\n' '  ' | cut -c1-180)"
    perf_readiness_failures+=("Kafka consumer group $group: CLI error: ${output:-command failed}")
    return 1
  fi

  if ! awk -v group="$group" -v minimum="$min_members" \
      '$1 == group && $(NF-1) == "Stable" && $NF ~ /^[0-9]+$/ && $NF >= minimum { found=1 } END { exit !found }' \
      <<<"$output"; then
    output="$(printf '%s' "$output" | tr '\r\n' '  ' | cut -c1-180)"
    perf_readiness_failures+=("Kafka consumer group $group must be Stable with at least $min_members members: ${output:-no state returned}")
    return 1
  fi
  return 0
}

perf_probe_kafka_topics() {
  local expected_partitions=3
  local configured_partitions output topic partition_count observed
  configured_partitions="$(printenv KAFKA_TOPIC_PARTITIONS 2>/dev/null || true)"
  if [[ -n "$configured_partitions" ]]; then
    expected_partitions="$configured_partitions"
  fi
  if [[ ! "$expected_partitions" =~ ^[1-9][0-9]*$ ]]; then
    perf_readiness_failures+=("Kafka topic partition expectation is invalid: $expected_partitions")
    return 1
  fi
  if ! output="$("$@" exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --describe 2>&1)"; then
    output="$(printf '%s' "$output" | tr '\r\n' '  ' | cut -c1-180)"
    perf_readiness_failures+=("Kafka topic metadata: CLI error: $output")
    return 1
  fi
  while IFS= read -r topic; do
    [[ -z "$topic" ]] && continue
    partition_count="$(awk -v wanted="$topic" '
      $1 == "Topic:" && $2 == wanted {
        for (i = 1; i < NF; i++) {
          if ($i == "PartitionCount:") {
            print $(i + 1)
            exit
          }
        }
      }
    ' <<<"$output")"
    observed="$partition_count"
    [[ -n "$observed" ]] || observed="missing"
    if [[ "$partition_count" != "$expected_partitions" ]]; then
      perf_readiness_failures+=("Kafka topic $topic: expected $expected_partitions partitions, found $observed")
    fi
  done <<'TOPICS'
lab.s3.s5.command.transfer.external.v3
lab.s3.s5.command.transfer.inquire.v3
lab.s5.s3.event.operation-result.v3
lab.s3.s1.command.authorization.check.v2
lab.s1.s3.event.operation-result.v2
lab.s3.s2.command.funds.hold.v3
lab.s3.s2.command.transfer.internal.v3
lab.s3.s2.command.funds.capture.v3
lab.s3.s2.command.funds.release.v3
lab.s3.s2.command.operation.inquire.v3
lab.s2.s3.event.operation-result.v3
TOPICS
  return 0
}

perf_probe_stack() {
  local -a compose=("$@")
  # Base S3 readiness is PostgreSQL-only. Kafka is checked independently below
  # via the consumer-group stability probe because benchmark traffic requires consumers.
  local ready_regex='"status"[[:space:]]*:[[:space:]]*"ok".*"db"[[:space:]]*:[[:space:]]*"up"'
  local grafana_regex='"database"[[:space:]]*:[[:space:]]*"ok"'

  perf_readiness_failures=()
  perf_http_expect "S3 app (8083) readiness" "http://127.0.0.1:8083/ready" "$ready_regex" || true
  perf_http_expect "S3 app-2 (8085) readiness" "http://127.0.0.1:8085/ready" "$ready_regex" || true
  # The load generator enters through Nginx; verify that path as well as direct app ports.
  perf_http_expect "Performance proxy (8086)" "http://127.0.0.1:8086/ready" "$ready_regex" || true
  # The S1/S2/S4 provider stub must answer before any load is submitted.
  perf_http_expect "Neighbour stub (9000)" "http://127.0.0.1:9000/stub/stats" '.' || true
  # A broker ping alone does not prove that the S3 consumers have joined and received partitions.
  perf_probe_kafka_group "${compose[@]}" || true
  perf_probe_kafka_topics "${compose[@]}" || true
  perf_http_expect "Prometheus" "http://127.0.0.1:9090/-/healthy" '.' || true
  perf_probe_prometheus_targets || true
  perf_http_expect "Grafana" "http://127.0.0.1:3001/api/health" "$grafana_regex" || true
}

perf_collect_startup_diagnostics() {
  local -a compose=("$@")
  local container

  echo
  echo "===== Compose container state =====" >&2
  "${compose[@]}" ps -a >&2 || true

  echo
  echo "===== Docker state (including OOM and health status) =====" >&2
  for container in s3-db s3-kafka s3-app s3-app-2 \
      starter-java-prometheus-1 starter-java-grafana-1 \
      starter-java-neighbours-1 starter-java-perf-proxy-1; do
    docker inspect --format='{{.Name}} state={{.State.Status}} oom_killed={{.State.OOMKilled}} exit={{.State.ExitCode}}{{if .State.Health}} health={{.State.Health.Status}}{{end}}' \
      "$container" >&2 2>/dev/null || true
  done

  echo
  echo "===== Recent logs (last 100 lines per service) =====" >&2
  "${compose[@]}" logs --no-color --tail=100 \
    db kafka app app-2 neighbours perf-proxy prometheus grafana >&2 || true
}

perf_wait_for_stack() {
  local timeout_seconds="$1"
  local poll_seconds="$2"
  shift 2
  local -a compose=("$@")
  local started_at=$SECONDS
  local elapsed=0
  local last_report=-1
  local attempt=0

  while (( elapsed < timeout_seconds )); do
    attempt=$((attempt + 1))
    perf_probe_stack "${compose[@]}"

    if (( ${#perf_readiness_failures[@]} == 0 )); then
      echo "Stack ready: both S3 replicas report PostgreSQL readiness; Kafka group is stable; Prometheus has 2 healthy targets; Grafana database is ok."
      "${compose[@]}" ps
      return 0
    fi

    elapsed=$((SECONDS - started_at))
    if (( last_report < 0 || elapsed - last_report >= 10 )); then
      printf 'Waiting for performance stack (%ss/%ss; probe %s). Not ready: %s\n' \
        "$elapsed" "$timeout_seconds" "$attempt" "${perf_readiness_failures[*]}" >&2
      last_report="$elapsed"
    fi
    sleep "$poll_seconds"
    elapsed=$((SECONDS - started_at))
  done

  echo "ERROR: performance stack did not become ready within ${timeout_seconds}s." >&2
  echo "Last observed probe failures: ${perf_readiness_failures[*]}" >&2
  perf_collect_startup_diagnostics "${compose[@]}"
  return 1
}
