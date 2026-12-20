#!/usr/bin/env bash
# Unit tests for perf/lib/readiness.sh. No Docker daemon or network required.
set -Eeuo pipefail
source "$(dirname "$0")/lib/readiness.sh"

mock_mode="healthy"
mock_kafka_state="Stable"
mock_kafka_members=4
docker() {
  if [[ "$1" != "compose" ]]; then
    printf 'unexpected docker command: %s\n' "$*" >&2
    return 2
  fi
  shift
  case "$1" in
    exec)
      shift
      if [[ "$1" != "-T" || "$2" != "kafka" || "$3" != "/opt/kafka/bin/kafka-consumer-groups.sh" ]]; then
        printf 'unexpected Kafka CLI arguments: %s\n' "$*" >&2
        return 2
      fi
      if [[ "$mock_kafka_state" == "cli_error" ]]; then
        printf 'mock Kafka CLI failure\n' >&2
        return 1
      fi
      printf 'GROUP COORDINATOR (ID) ASSIGNMENT-STRATEGY STATE #MEMBERS\n'
      printf 's3-payment-service kafka:29092 (1) range %s %s\n' "$mock_kafka_state" "$mock_kafka_members"
      ;;
    ps)
      return 0
      ;;
    *)
      printf 'unexpected docker compose subcommand: %s\n' "$*" >&2
      return 2
      ;;
  esac
}
curl() {
  local url=""
  local arg
  for arg in "$@"; do url="$arg"; done

  case "$url" in
    http://127.0.0.1:8083/ready)
      printf '%s\n__PERF_HTTP_STATUS__200' '{"status":"ok","dependencies":{"db":"up","kafka":"up"}}'
      ;;
    http://127.0.0.1:8085/ready)
      if [[ "$mock_mode" == "app2_not_ready" ]]; then
        printf '%s\n__PERF_HTTP_STATUS__503' '{"status":"degraded","dependencies":{"db":"up","kafka":"down"}}'
      else
        printf '%s\n__PERF_HTTP_STATUS__200' '{"status":"ok","dependencies":{"db":"up","kafka":"up"}}'
      fi
      ;;
    http://127.0.0.1:8086/ready)
      printf '%s\n__PERF_HTTP_STATUS__200' '{"status":"ok","dependencies":{"db":"up","kafka":"up"}}'
      ;;
    http://127.0.0.1:9000/stub/stats)
      printf '%s\n__PERF_HTTP_STATUS__200' '{}'
      ;;
    http://127.0.0.1:9090/-/healthy)
      printf '%s\n__PERF_HTTP_STATUS__200' 'Prometheus Server is Healthy.'
      ;;
    http://127.0.0.1:9090/api/v1/targets?state=active)
      printf '%s\n__PERF_HTTP_STATUS__200' '{"status":"success","data":{"activeTargets":[{"health":"up"},{"health":"up"}]}}'
      ;;
    http://127.0.0.1:3001/api/health)
      printf '%s\n__PERF_HTTP_STATUS__200' '{"database":"ok","version":"11.1.0"}'
      ;;
    *)
      printf 'unexpected URL in readiness test: %s\n' "$url" >&2
      return 2
      ;;
  esac

  if [[ "$mock_mode" == "transport_error" && "$url" == "http://127.0.0.1:8083/ready" ]]; then
    printf 'mocked empty reply from server\n' >&2
    return 52
  fi
}

assert_contains() {
  local needle="$1"
  local haystack="$2"
  if [[ "$haystack" != *"$needle"* ]]; then
    printf 'ASSERTION FAILED: expected [%s] in [%s]\n' "$needle" "$haystack" >&2
    exit 1
  fi
}

perf_probe_stack docker compose
if (( ${#perf_readiness_failures[@]} != 0 )); then
  printf 'Healthy stack unexpectedly failed: %s\n' "${perf_readiness_failures[*]}" >&2
  exit 1
fi
echo "PASS: all services healthy"

mock_mode="app2_not_ready"
perf_probe_stack docker compose
if (( ${#perf_readiness_failures[@]} != 1 )); then
  printf 'Expected exactly one app-2 failure, got: %s\n' "${perf_readiness_failures[*]}" >&2
  exit 1
fi
assert_contains "S3 app-2 (8085) readiness: HTTP 503" "${perf_readiness_failures[*]}"
assert_contains '"kafka":"down"' "${perf_readiness_failures[*]}"
echo "PASS: HTTP 503 includes the failed dependency body"

mock_mode="transport_error"
perf_probe_stack docker compose
assert_contains "S3 app (8083) readiness: transport error" "${perf_readiness_failures[*]}"
assert_contains "mocked empty reply from server" "${perf_readiness_failures[*]}"
echo "PASS: transport failures are reported with their curl diagnostics"

mock_mode="healthy"
mock_kafka_state="PreparingRebalance"
perf_probe_stack docker compose
assert_contains "Kafka consumer group s3-payment-service must be Stable with at least 4 members" "${perf_readiness_failures[*]}"
echo "PASS: benchmark readiness waits for a stable Kafka consumer group"

mock_kafka_state="Stable"
mock_kafka_members=2
perf_probe_stack docker compose
assert_contains "Kafka consumer group s3-payment-service must be Stable with at least 4 members" "${perf_readiness_failures[*]}"
echo "PASS: benchmark readiness requires all four expected Kafka consumers"

mock_kafka_members=4
if ! perf_wait_for_stack 5 1 docker compose; then
  printf 'perf_wait_for_stack failed to forward its Compose command: %s\n' "${perf_readiness_failures[*]}" >&2
  exit 1
fi
echo "PASS: readiness wait forwards Docker Compose to every probe and final ps"
