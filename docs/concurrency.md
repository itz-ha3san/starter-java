# S3 Database Concurrency

## Scope and ownership

This document records the two S3 critical sections selected for Session 10. Per S1 team clarification, `source.limit` returned by `POST /api/v1/accounts/transfer-check` is the account's **daily cumulative** transfer cap: S1 owns the configured cap value while S3 sums today's outgoing transfers (UTC day window, excluding `RISK_REJECTED`, `HOLD_FAILED`, `FAILED`, and `REVERSED`) and rejects requests whose cumulative total exceeds `source.limit`. Before summing and inserting inside the write transaction, S3 acquires a transaction-scoped PostgreSQL advisory lock keyed by `source_account_id` (`pg_advisory_xact_lock(hashtextextended('s3-daily-limit:' || source_account_id, 0))`) so concurrent requests with distinct idempotency keys serialize and cannot overshoot the daily cap under `READ COMMITTED`. Keep S4 aligned so `max_daily_amount` operates only as an independent risk threshold returning `REVIEW`. S3's persistence-level critical section remains the Saga step ledger.

## Critical section 1: creating a Saga step

**Invariant:** for a given transfer and logical step, at most one persisted Saga step and one operation ID may exist. Concurrent schedulers, webhook handlers, or service instances must converge on the same canonical row.

**Database protection:**
- `saga_steps` has primary key `id`, unique `operation_id`, and `UNIQUE (transfer_id, step)` (migration V3).
- Creation uses `INSERT ... ON CONFLICT DO NOTHING`, followed by a lookup using the logical key `(transfer_id, step)`.
- The deterministic step/operation identifiers make repeated requests converge. A collision on an unrelated primary key must not be treated as a successful logical-key conflict; the repository verifies the canonical row and fails when it cannot find the requested logical step.

**Locking and external effects:** the unique constraint is the serialization point for creation. No in-memory mutex is used. Network/Kafka dispatch happens through the outbox and is not performed while holding a database row lock.

**Concurrency test:** `SagaExternalTransferSettlementE2ETest.concurrentSagaStepCreationConvergesOnOneOperationId` runs ten independent transactions behind a start latch, repeated twenty times against PostgreSQL Testcontainers. It asserts every worker receives the same step ID and operation ID and that exactly one matching database row exists. The fixture is committed before workers start; the test does not wrap the workers in one outer transaction.

## Critical section 2: accepting S5's final settlement decision

**Invariant:** one external transfer can have only one authoritative final S5 decision. S3 must never enqueue both CaptureFunds and ReleaseFunds for the same transfer. A transfer is not finalized until S2 confirms the corresponding Capture or Release.

**Database protection:**
- S5 result handling locks the transfer row with `SELECT ... FOR UPDATE` before applying the result.
- `processed_events` deduplicates a consumer/event pair and validates that a repeated event ID has the same transfer and payload identity.
- `s5_final_decisions.transfer_id` is a primary key; the decision row is immutable (migration V5).
- The final-decision claim and the corresponding outbox command are persisted in the same transaction. The outbox dispatcher performs external delivery after commit.
- An S5 execution REJECTED response is not authoritative proof that the external transfer failed; it cannot trigger ReleaseFunds. Compensation requires an authoritative S5 inquiry snapshot with status FAILED.

**Lock order:** acquire the transfer row lock first, then register/deduplicate the incoming event and claim the final decision, then persist the state/audit/outbox changes. Do not make HTTP or Kafka calls inside this transaction. Code paths that need multiple transfer locks must acquire them in stable transfer-ID order.

**Concurrency test:** `SagaExternalTransferSettlementE2ETest.concurrentSettledAndRejectedS5ResultsCreateOnlyOneCapture` races five SETTLED and five REJECTED deliveries across ten independent transactions, repeated twenty times. It inspects persisted state: ten processed events, one SETTLED final-decision row, one Capture outbox command, no Release command, one capture-requested event, and a still-CLEARING transfer until S2 confirms Capture.

## Database error policy

- PostgreSQL SQLSTATE `23505` is mapped to HTTP 409 Problem Details with code `CONFLICT`; application-level idempotency-key reuse continues to use its more specific conflict code.
- SQLSTATE `40001` (serialization failure) and `40P01` (deadlock) are mapped to HTTP 409 after the transaction boundary. They must be retried only by replaying the **entire transaction** in a fresh transaction, at most three attempts, with bounded backoff. Never retry an individual SQL statement inside a transaction already marked rollback-only.
- The current change adds the conflict response mapping; it does not introduce a transaction-replay mechanism. Transaction retries remain an implementation item until a caller can safely replay the whole unit of work. Outbound HTTP retry is separate and is not a database transaction retry.
- Other database connectivity/commit failures remain retryable service-unavailable responses. An unknown commit outcome must be handled through the existing idempotency/inbox contract, not by blindly replaying a non-idempotent effect.

## Test execution expectations

The focused PostgreSQL concurrency tests use real Testcontainers PostgreSQL, separate worker transactions, a committed fixture, a synchronized start, and database-state assertions. Run the focused suite locally for twenty repetitions and configure CI to exercise at least ten repetitions. The two-instance HTTP verification and end-to-end Idempotency-Key HTTP race are separate Session 10 requirements and must be recorded only after they have actually been run.
