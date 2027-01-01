#!/usr/bin/env bash
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SMOKE_ENV_FILE="${SMOKE_ENV_FILE:-$ROOT_DIR/../labbank-platform/smoke.env}"

if [[ ! -f "$SMOKE_ENV_FILE" ]]; then
  echo "Missing smoke environment file: $SMOKE_ENV_FILE" >&2
  echo "Set SMOKE_ENV_FILE to the existing local smoke.env file." >&2
  exit 2
fi

# smoke.env is a trusted local file. Never commit it.
set -a
# shellcheck disable=SC1090
source "$SMOKE_ENV_FILE"
set +a

: "${SEED_NATIONAL_CODE:?SEED_NATIONAL_CODE is required in smoke.env}"
: "${SEED_PASSWORD:?SEED_PASSWORD is required in smoke.env}"
: "${SOURCE_ACCOUNT_NUMBER:?SOURCE_ACCOUNT_NUMBER is required in smoke.env}"
: "${SOURCE_SHEBA:?SOURCE_SHEBA is required in smoke.env}"
: "${DEST_ACCOUNT_NUMBER:?DEST_ACCOUNT_NUMBER is required in smoke.env}"
: "${DEST_SHEBA:?DEST_SHEBA is required in smoke.env}"
: "${AMOUNT:?AMOUNT is required in smoke.env}"

export LABBANK_LIVE_TESTS=true
export S1_BASE_URL="${S1_BASE_URL:-http://localhost:8081}"
export S3_BASE_URL="${S3_BASE_URL:-http://localhost:8083}"

cd "$ROOT_DIR"
mvn -B -Dtest="LiveS2HoldIntegrationTest" test
mvn -B -Dtest="LiveComposeIntegrationTest,LiveIdempotencyIntegrationTest,LiveTransferRiskAssessmentE2ETest" test
