# Live Compose integration tests

These are opt-in, read-only tests against an already running LabBank stack.
They do not create, update, cancel, or otherwise mutate payment data.

## Requirements

- S1 and S3 are reachable at their local HTTP ports.
- The local smoke.env file contains SEED_NATIONAL_CODE and SEED_PASSWORD.
- TRANSFER_ID identifies an existing transfer owned by that seed customer.
- Java 17+ and Maven are available.

## Run

From the S3 repository root, in PowerShell:

    $env:TRANSFER_ID = "existing-transfer-uuid"
    mvn -B -Dtest=LiveComposeIntegrationTest test

Or from Git Bash:

    TRANSFER_ID="existing-transfer-uuid" ./scripts/live-integration-tests.sh

The script reads ../labbank-platform/smoke.env by default. Set SMOKE_ENV_FILE
to an absolute path if the repositories are not siblings.

## Coverage

- S1 customer login and authenticated /auth/me.
- S3 authenticated read of an existing transfer.
- S3 authenticated read of transfer event history, including CREATED.
- S3 rejects an unauthenticated transfer lookup with HTTP 401.

The tests do not claim to validate the full S1-S6 saga. Separate scenario tests
are needed for mutation flows and downstream settlement/reconciliation.

## Frontend tests

The frontend Vitest suite covers the S3 liveness/readiness indicator. Run
these commands from frontend/:

    npm test
    npm run lint
    npm run build
