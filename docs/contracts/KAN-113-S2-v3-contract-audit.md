# KAN-113 — S2 REST v3 contract audit and integration handoff

**Status:** implementation alignment documented; provider OpenAPI v3.0.0 is still an external acceptance dependency.  
**Scope:** S3 consumer/REST adapter. This document is an implementation audit and handoff, **not** a substitute for the provider's machine-readable OpenAPI contract.

## 1. Contract source and version control

The expected provider source identified for S2 is:

`src/Ledger_and_Inventory_Service/OpenApi/OpenApi_LedgerAndInventory.yaml`

The checked-in consumer-side file `docs/contracts/source/OpenApi_LedgerAndInventory.yaml` is version **1.0.0**. It must not be represented as the provider's v3.0.0 contract.

The accompanying handoff refers to `s2-s3-v2.md` while describing contract version 3.0.0. Confirm the document's canonical version and ensure it matches the YAML `info.version` and the deployed provider API before generating or accepting DTOs.

**Acceptance requirement:** obtain the authoritative provider YAML (or an immutable provider commit/release reference), validate it, and compare every consumed operation, schema, enum, header, security requirement, and error response against the S3 adapter and tests.

## 2. Current S3 adapter boundaries observed in this repository

The current implementation is intentionally a consumer adapter:

- REST mutations are limited to **Hold, Capture, and Release**.
- Transfer and operation inquiries are read-only.
- S3 does **not** call the S2 Reverse operation and does not request `ledger.reverse`.
- The existing Kafka transport remains available; `S2_TRANSPORT=KAFKA` is the safe default.
- REST requests use Bearer service-token authentication, `Idempotency-Key`, and `X-Correlation-ID`.
- Non-loopback REST endpoints require HTTPS when sending the service token.
- REST-pinned transfers are not silently re-enqueued through Kafka.
- Mutation identity and exact request body are persisted before dispatch; retry must preserve the same key/body.
- Inquiry handling does not treat a 404 by itself as proof that an earlier in-flight mutation cannot commit.

Relevant implementation files:

- `src/main/java/edu/softwarelab/starter/integration/s2/S2RestOperationsClient.java`
- `src/main/java/edu/softwarelab/starter/service/S2RestMutationService.java`
- `src/main/java/edu/softwarelab/starter/domain/S2RestOperationRepository.java`
- `src/main/java/edu/softwarelab/starter/service/S2CommandPublisher.java`
- `env.example`

These are repository inspection findings, not a claim that wire-level compatibility with provider v3 has been established.

## 3. Required S3/S2 behavior to verify against provider OpenAPI v3

### Authentication and scopes

- HTTPS with an opaque service Bearer token.
- S3's required scopes are `ledger.holds` and `ledger.read`.
- S3 must not possess or use `ledger.reverse`; reversal is owned by S6 after the required human approval.

### Idempotency and uncertain outcomes

- Persist the exact request body and idempotency key before sending a mutation.
- Reuse the same key and identical body when retrying; never create a new key merely because the response was lost.
- The handoff specifies at least 24 hours of provider idempotency retention.
- Timeout, disconnect, and 5xx are potentially unknown outcomes. Reconcile through operation/transfer inquiry before deciding what to do next.
- A 404 inquiry response alone does not prove that an earlier in-flight request cannot still commit.
- Inspect problem details on 409; the handoff identifies `IDEMPOTENCY_KEY_REUSED` for same-key/different-body requests.

### Capture and Release

- Capture supports INTERNAL and EXTERNAL flows.
- Release is the pre-Capture compensation path and must be safe to retry.
- A definitive `422 INSUFFICIENT_FUNDS` has no financial effect.
- Blocked-account behavior and all definitive no-effect error codes must be confirmed from the provider OpenAPI and integration tests.

### Inquiry

- S3 reads `GET /api/v1/transfers/{transfer_id}/operations` with `ledger.read`.
- The handoff describes `REVERSED` as including the original capture and linked reversal.
- Transfer states described in the consumer handoff: `ACTIVE`, `RELEASED`, `EXPIRED`, `CAPTURED`, `REVERSED`.
- Verify exact response property names and types against the authoritative YAML; do not infer them from prose.

## 4. Reversal ownership boundary (S6)

S3 must not invoke Reverse. S6 owns reversal after human approval and uses the S2 Reverse API with its own identity and `ledger.reverse` scope.

The supplied S6 handoff describes:
- consuming an approval through `/api/v1/approvals/{approval_id}/consume`;
- carrying `Idempotency-Key` and `X-Correlation-ID`;
- submitting reason, case_id, approval_id, entry_id, and integer-IRR amount;
- full reversal only;
- atomic persistence of reversal, balances, outbox, receipt, and audit evidence;
- retrying with the same key/body and inspecting 409 problem details.

These are S6/provider acceptance points, not S3 REST mutation features. Do not add a Reverse call to the S3 adapter.

## 5. Events and delivery

The supplied handoff describes `ledger.EntryPosted` with `entry_type: REVERSAL`, original `reference_id`, and `reverses_entry_id`. Delivery is at least once; consumers must deduplicate by `event_id` and must not assume ordering or immediate delivery.

S4/shared-broker event integration remains a cross-service acceptance item.

## 6. Test and environment evidence

The handoff reports:
- S2 local PostgreSQL integration coverage for internal/external reversal, rollback, retry, races, authorization, and approval evidence;
- S6 simulated in those tests;
- RabbitMQ delivery tests using a test broker;
- a reported 297-test run before adding missing-approval cases, followed by a 298/299 run affected by a transient RabbitMQ initial-connection failure, with isolated RabbitMQ tests passing afterward;
- earlier S3 local validation dated 2026-12-12 reporting 125 tests passed, Redocly OpenAPI validation passed, frontend build passed, and no EF model changes.

These results are **reported handoff evidence** and have not been independently rerun as part of this documentation change. Do not treat them as CI or deployed-environment evidence.

Still pending:
1. authoritative provider OpenAPI v3.0.0 YAML and immutable source/deployment reference;
2. schema-by-schema and operation-by-operation S3 contract comparison;
3. S3 against deployed S2 using real test credentials;
4. S3/S6 acceptance, including real approval consume/retry behavior;
5. S4 event integration against the shared broker;
6. deployment/migration and live-credential verification.

## 7. Completion criteria for KAN-113

KAN-113 can be considered complete only when:
- the authoritative provider OpenAPI v3.0.0 source is available and version/deployment provenance is confirmed;
- the S3 adapter and contract tests match that source, including DTO fields, enums, headers, security scopes, and error semantics;
- automated checks for the resulting change pass;
- provider-side acceptance confirms the contract corresponds to the target deployment.

Until then, keep KAN-113 In Progress. This document records the current implementation boundary and the exact remaining evidence; it does not claim provider v3 contract acceptance.
