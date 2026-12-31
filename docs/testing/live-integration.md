# Live Compose integration tests

These opt-in tests run against an already running LabBank Compose stack.
Unlike read-only health checks, the payment flow test **creates a real transfer**
using the seed customer's source account and the configured destination account.
Use dedicated test accounts and a safe test amount. Each run creates a new
transfer with a fresh Idempotency-Key; the test does not delete it.

## Requirements

- S1 and S3 are reachable at their local HTTP ports.
- The local `../labbank-platform/smoke.env` file contains:
  - `SEED_NATIONAL_CODE` and `SEED_PASSWORD`
  - `SOURCE_ACCOUNT_NUMBER` and `SOURCE_SHEBA`
  - `DEST_ACCOUNT_NUMBER` and `DEST_SHEBA`
  - `AMOUNT`
- Java 17+ and Maven are available.
- The source account belongs to the seed customer and the configured accounts
  are valid in the running local environment.

Do not commit `smoke.env`; it contains local credentials and test configuration.

## Run

Start the LabBank Compose stack, then run this from the S3 repository root in
Git Bash:

    ./scripts/live-integration-tests.sh

The script reads `../labbank-platform/smoke.env` by default. If the repositories
are not siblings, set `SMOKE_ENV_FILE` to the local file path before running.

## Coverage

- S1 customer login and authenticated `/api/v1/auth/me`.
- S3 creates a transfer using `POST /api/v1/transfers` and a unique
  `Idempotency-Key`.
- S3 returns the newly created transfer from `GET /api/v1/transfers/{id}`.
- S3 exposes the new transfer's event history, including `CREATED`.
- S3 rejects an unauthenticated transfer lookup with HTTP 401.

The test verifies creation and immediate read-back. It does not wait for the
asynchronous S1-S6 saga to reach a final settlement status.

## Frontend tests

The frontend Vitest suite covers the S3 liveness/readiness indicator. Run
these commands from `frontend/`:

    npm test
    npm run lint
    npm run build
