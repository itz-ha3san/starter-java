# AGENTS.md

## What this repository is

LabBank S3 Payment Service, one of six services of a teaching core-banking system.

Owns: payment orchestration, transfer lifecycle and payment state.

Does not own: account balances, ledger entries, risk decisions, settlement execution or reconciliation.

API contract: `openapi/Payment.yaml`.

## Commands

### Backend
- Build: `mvn -B -DskipTests package`
- Tests and verification: `mvn -B verify`
- Backend verification may require Docker for Testcontainers-based tests.
### Frontend
Run from the `frontend/` directory:
- Lint: `npm run lint`
- Tests: `npm test`
- Build: `npm run build`

### Local deployment
- Run services: `docker compose up -d --build`

Run and verify these commands on a fresh clone before committing this file. A change is done only when the build, applicable lint checks and all tests pass.

## Project rules

- Money is an integer number of rials (`int64`), never float.
- Errors use `application/problem+json` with a `code`.
- Every POST that changes data accepts `Idempotency-Key`.
- Every outbound call has a timeout.
- Preserve every nonblank incoming `X-Correlation-ID` exactly as received. Generate a UUID only when the header is missing or blank.
- Never log passwords, tokens or full national codes.
- Read configuration from environment variables.
- S3 orchestrates payments; it does not own ledger, risk or settlement decisions.

## Workflow

- Use a separate branch for each bug or story.
- Keep one bug or story per pull request, about 400 changed lines or fewer.
- Write the failing test first, in its own commit.
- Never weaken an assertion to make a test pass.
- Run the relevant tests and full verification before opening a PR.

## Never do

- Add, print or commit secrets, keys or tokens.
- Commit `.env` files.
- Edit an already-merged database migration; add a new migration instead.
- Disable, skip or delete tests, linters or CI steps.
- Change the API contract without notifying dependent teams.
- Run destructive commands such as `docker compose down -v`, `git push --force` or dropping tables.
- Do not commit, push or create pull requests unless explicitly requested.
- Do not overwrite or discard existing user changes.
- Keep bug fixes limited to the files required by the issue.

## Where things are

- `src/main/java/edu/softwarelab/starter/api/`: HTTP controllers
- `src/main/java/edu/softwarelab/starter/service/`: business logic
- `src/main/java/edu/softwarelab/starter/domain/`: domain models
- `src/main/resources/db/migration/`: database migrations
- `openapi/`: API contracts
- `docs/adr/`: architecture decisions
