# S2 / S3 consumer contract v3.0.0 — implementation alignment

- Provider: S2 (Ledger & Inventory)
- Consumer: S3 (Payment Orchestration)
- Provider handoff received: 2026-12-18
- Provider baseline: 2026-12-12
- Status: **consumer implementation alignment in progress; provider OpenAPI v3 and joint S3/S6 acceptance pending**

This document records S3's interpretation of the supplied S2 v3.0.0 Markdown handoff. It is not a replacement for the provider's machine-readable OpenAPI. The handoff identifies the authoritative S2 OpenAPI source path in the S2 repository, but that v3 YAML was not included in the files supplied to S3. The archived S2 OpenAPI in this repository is still v1 and must not be used as evidence that the v3 response schema has been validated.

## Authentication and least privilege

S2 issues a cryptographically random opaque service token to S3. It is not a JWT and there is no OAuth token endpoint. S3 sends it only as Authorization: Bearer over HTTPS. S2 stores only the SHA-256 token hash; S3 must keep the original value in the deployment secret store/environment and must never commit, log, persist in browser state or return it.

S3 requires only:

| S3 operation | Scope |
|---|---|
| Hold creation/read, Capture, Release | ledger.holds |
| Transfer/operation inquiry and ledger reads | ledger.read |

S3 must not receive ledger.reverse, ledger.post or ledger.accounts. Reverse is initiated by S6 with its separate identity and ledger.reverse permission. A valid identity without scope receives 403; missing/invalid/revoked/expired service tokens receive 401. Authentication must remain enabled in production. Token rotation is an operator-controlled overlap of separately indexed hashes; no automatic issuance or delivery is claimed.

## S3-owned REST operations

The supplied v3 handoff defines these S3-facing operations:

| Method | Path | S3 permission | Purpose |
|---|---|---|---|
| POST | /api/v1/holds | ledger.holds | Reserve funds |
| GET | /api/v1/holds/{holdId} | ledger.holds | Read persisted Hold |
| POST | /api/v1/holds/{holdId}/capture | ledger.holds | Consume Hold and post transfer |
| POST | /api/v1/holds/{holdId}/release | ledger.holds | Release an unconsumed reservation |
| GET | /api/v1/transfers/{transferId}/operations | ledger.read | Read current transfer/Hold/Capture/Reversal snapshot |
| GET | /api/v1/operations?operation=...&idempotency_key=... | ledger.read | Read the original operation receipt/result |

All monetary values are integer IRR. Each financial POST requires an operation-scoped Idempotency-Key (1–128 nonblank characters) and X-Correlation-ID. S3 must durably persist the exact request identity and body before dispatch. Same key/body replays the original success for at least 24 hours; changed body/resource under the same key returns 409 IDEMPOTENCY_KEY_REUSED. Financial effects, successful receipt and outbox records commit atomically.

Capture may be INTERNAL or EXTERNAL. For EXTERNAL capture, S2 credits its configured CLEARING account. A blocked source/destination returns 422 ACCOUNT_BLOCKED without consuming the Hold. The persisted Capture entry identifier is capture_entry_id. Release is permitted on blocked accounts; RELEASED/EXPIRED is idempotently 200; CAPTURED is 409 HOLD_ALREADY_CAPTURED. S3 must never Release a captured Hold.

## S6-owned reversal boundary

S3 does not call POST /api/v1/journal-entries/{entryId}/reverse, does not publish a Kafka Reverse command, and must not hold or use ledger.reverse.

When compensation is required after a journal has posted, the case and human approval are coordinated with S6. S6 calls S2 Reverse using S6 identity, ledger.reverse, the original entry ID, full debit amount, reason, case ID, approval ID, correlation ID and an idempotency key. Partial reversal is unsupported. S2 consumes the approval through S6 and commits approval evidence, reversal journal, balances, outbox event and receipt atomically. S3 has no authority to bypass that approval boundary. Before Capture, use Release rather than Reverse.

S2 returns a ledger.EntryPosted outbox event for a committed REVERSAL with reference_id and reverses_entry_id. Delivery is at least once; consumers deduplicate by event_id; order and delay are not guaranteed. The supplied handoff points to S2's events/ledger.md for the event envelope and S4 consumer responsibilities. S3 does not invent an additional reversal callback or treat a Kafka acknowledgement as reversal confirmation.

## Inquiry and reconciliation

S3 may use GET /api/v1/transfers/{transferId}/operations with ledger.read to observe a committed transfer state. The supplied state vocabulary is:

- ACTIVE: Hold exists and is not past its deadline.
- RELEASED: reservation released without Capture.
- EXPIRED: deadline passed; persisted Hold may still be ACTIVE until the expiry worker runs.
- CAPTURED: Capture journal committed; Hold remains CAPTURED.
- REVERSED: full reversal committed; Hold remains CAPTURED and the snapshot includes original Capture plus linked reversal.

The handoff describes transfer_id, state and observed_at, but does not include the full v3 response schema or exact nested journal field definitions. S3 therefore parses only the transfer identity/state needed for reconciliation and does not infer journal IDs, reversal amount or nested shapes from the old v1 OpenAPI.

The opt-in S3 reconciliation worker:
- queues transfers entering local SETTLED state through a PostgreSQL trigger in the same commit;
- claims bounded batches with FOR UPDATE SKIP LOCKED and expiring leases, safe across multiple S3 instances;
- observes S2 snapshots using read-only ledger.read;
- changes local SETTLED -> REVERSED only after a same-transfer REVERSED snapshot, using a version-checked update and an audit event;
- performs no Capture, Release or Reverse action; unknown state, 404, timeout, 5xx, mismatch and auth/scope failures are rescheduled with bounded backoff.

S2_TRANSFER_RECONCILIATION_ENABLED defaults to false. It must remain off until S2's real HTTPS endpoint, S3 token with ledger.read (and ledger.holds for REST Saga), operational polling capacity and S3/S6 joint acceptance have been confirmed. The initial cadence and batch limits are configuration defaults, not a provider SLA; production polling throughput/retention require load testing and a business-defined reversal observation window.

## Unknown outcomes and recovery

Timeout, disconnect or 5xx is always an unknown result. Keep the original operation key and exact body. Retry the identical write only with that identity, or query the original operation/key or transfer snapshot and reconcile with the responsible service. A 404 only says no committed result was visible at the snapshot time; it does not prove that the original in-flight request cannot commit later. Do not start a new key, do not release a captured transfer, and do not infer S6 approval consumption from a pending-approval listing.

After the 24-hour receipt guarantee, reconcile by transfer ID and journal references before any financial mutation. No automatic release of S6 approval, automatic Reverse, or automated approval-consumption retry is implemented in S3.

## External acceptance and deployment gates

- Obtain the provider's exact S2 OpenAPI v3.0.0 YAML and verify both Inquiry response shapes and all REST DTOs against it. Until then, nested Capture/Reversal journal fields are intentionally not consumed by S3.
- Configure the actual reachable S2 HTTPS endpoint and the opaque S3 service token privately. S3 receives only ledger.read and ledger.holds; S6 receives its separate ledger.reverse identity.
- Apply S2 migrations including 20261212130000_AddReversalCaseId and validate runtime database grants.
- Complete a shared S3/S2 integration test, and S6 approval consume/retry test using the real S6 service endpoint and separate credentials.
- Validate ledger.EntryPosted event schema, deduplication and shared broker behavior with the responsible consumer (S4).
- Load/soak test Inquiry polling, HTTP connection pools, database queue/index contention, Kafka lag and multi-instance lease recovery. The supplied S2 local tests do not certify S3/S6 deployment or production load.

This document reflects the S2 v3.0.0 Markdown handoff provided to S3. It does not certify provider deployment, secret delivery, TLS configuration, S3/S6 acceptance or production readiness.
