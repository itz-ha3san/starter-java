# KAN-109 — S2 REST mutations and inquiry (consumer-side implementation)

> **وضعیت نسخه‌ای:** جزئیات Reverse و scopeهای این گزارش متعلق به طراحی v2 تاریخی است. قرارداد فعال v3.0.0، Reverse را منحصراً به S6 می‌دهد؛ S3 فقط Hold/Capture/Release و read-only Inquiry را مصرف می‌کند. مبنای جاری در [S2-v3-consumer-contract.md](../contracts/S2-v3-consumer-contract.md) است.



- Date: 2026-12-14
- Parent: `KAN-104`
- Status: implementation branch prepared; **not ready for production activation or Done**.
- Provider baseline: S2 contract v2.0.0 (2026-12-12)

## Implemented in this change set

### REST adapter

`S2RestOperationsClient` adds typed calls for:

- `GET /api/v1/holds/{holdId}`
- `POST /api/v1/holds/{holdId}/release`
- `POST /api/v1/holds/{holdId}/capture`
- `POST /api/v1/journal-entries/{entryId}/reverse`
- `GET /api/v1/transfers/{transferId}/operations`
- `GET /api/v1/operations?operation=...&idempotency_key=...`

The adapter sends the service Bearer token and correlation ID, uses bounded timeout/retry settings, and disables redirects so a service credential is not forwarded to another origin. A credential may be sent only over HTTPS, except loopback HTTP for local development/testing.

Mutation commands are deterministic for a transfer. A retry uses the same operation-scoped idempotency key and the exact persisted request body. The response validator binds a Hold to both the expected `hold_id` and `transfer_id`; Capture additionally binds `capture_entry_id` to the returned journal entry and transfer reference; Reverse binds `reverses_entry_id` to the original journal entry.

The Capture DTO explicitly maps the v2 wire field `capture_entry_id`. The old v1 typo `captured_entry_id` must not be used.

### Persistence and recovery identity

`V13__s2_rest_mutation_operation_persistence.sql` creates `s2_rest_operations` for CAPTURE, RELEASE and REVERSE. Before dispatch, S3 persists:

- transfer ID and original correlation ID;
- operation and operation-scoped idempotency key;
- target resource (`hold_id` or original journal `entry_id`);
- exact request body;
- operation status and, after confirmation, result resource ID and response body.

`S2RestOperationRepository.prepare` rejects any change to the persisted correlation ID, key, target resource or exact request body. The original correlation ID is kept for inquiry and retries, not replaced with a new one after a process restart.

`S2RestMutationService.recoverOperation` uses the persisted operation key to query S2's receipt. A committed receipt is decoded and checked against the stored transfer/resource identity before marking the operation APPLIED. A 404 receipt inquiry only updates the local status to UNKNOWN; it is not a definitive rejection and does not permit a new key. A malformed or mismatched receipt also remains UNKNOWN.

### Outcome mapping

Only outcomes explicitly guaranteed by the v2 handoff are treated as definite no-effect results:

- Capture + `422 ACCOUNT_BLOCKED` is a terminal business rejection.
- Release + `409 HOLD_ALREADY_CAPTURED` is a terminal rejection; compensation must use Reverse where permitted.
- Reverse + `409 ENTRY_ALREADY_REVERSED` or `409 ENTRY_NOT_REVERSIBLE` is terminal.
- Reverse + `422 INSUFFICIENT_FUNDS` has no financial effect, but v2 explicitly permits retrying the same failed request/key after liquidity is restored. S3 keeps it non-terminal/UNKNOWN so a later call reuses the same key and exact body rather than permanently blocking the operation.

Other HTTP errors, unspecified Capture conflicts, 5xx, transport failures and incomplete responses remain UNKNOWN. UNKNOWN is never automatically converted into release or reverse.

### Safety guard for the previous Hold-only feature flag

The old `S2_REST_HOLD_ENABLED` switch could send the Hold through REST while later Capture/Release/Execute steps remained on Kafka. That split-transport Saga is unsafe. Startup now fails fast when the Hold-only flag is enabled. Keep it `false` until KAN-110 provides a single transport selection for the full Saga.

## Tests added

- WireMock coverage for Get Hold, Release, Capture (INTERNAL/EXTERNAL), Reverse, both Inquiry endpoints, query encoding, auth, correlation, body/header identity, retry and conservative UNKNOWN mapping.
- WireMock checks that redirects are not followed when the service Bearer credential is present.
- Service tests for persist-before-dispatch, replay from APPLIED, timeout/UNKNOWN, concurrent success, definitive rejection, database failure after provider commit, receipt-based recovery, 404 Inquiry and mismatched receipt rejection.
- PostgreSQL/Testcontainers integration tests for migration V13, correlation/key/body immutability, recovery query, operation/result persistence and uniqueness.
- Tests for refusing to activate the old Hold-only REST toggle.

## Explicitly not complete / blockers

1. **KAN-113 — S2 machine-readable OpenAPI v2.0.0:** the two Markdown handoff files do not fully define request/response schemas for all v2 operations. The current repository's previous OpenAPI is v1 and contains at least one superseded field spelling. The capture/release request DTOs and response shape must be checked against the provider's actual v2 OpenAPI before calling the adapter contract-complete.
2. **KAN-110 — whole-Saga transport routing:** `S2RestMutationService` is an isolated adapter/service and is not yet wired to SagaDriver/outbox/result handling. Kafka is still the only production Saga path. Do not enable REST per-operation or for Hold alone.
3. **KAN-112 — provider deployment and acceptance:** S2 says v2 changes are still local; migrations, deployment, HTTPS endpoint, private S3 token, scopes and joint S2/S3 test are outstanding.
4. Provider acceptance of S1 `source.owner_id` remains separately tracked in KAN-111.

## Validation commands

Run from the repository root after applying migrations and with Docker available for Testcontainers:

```bash
mvn -B -Dtest=S2RestOperationsClientTest,S2RestMutationServiceTest,S2RestHoldClientTest test
mvn -B -Dtest=S2RestOperationPostgresIntegrationTest test
mvn -B verify
```

This implementation was statically inspected, but these Maven/Testcontainers commands were **not executed in the current environment** because Maven and Docker are unavailable. Do not mark KAN-109 Done or the PR ready to merge until CI passes and KAN-113 has supplied the provider's machine-readable v2 contract.
