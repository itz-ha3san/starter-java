# Customer transfer status freshness policy (KAN-45)

## Decision

S3's persisted `transfers` row is the source of truth for the customer status endpoint. The endpoint is a read-only projection of the latest state that S3 has durably accepted and validated. `last_updated_at` is the row's `updated_at` value; it is not the time of the GET request or the provider event's claimed timestamp.

A Kafka broker acknowledgement, an S2/S5 command being written to the outbox, or an upstream `PENDING`/`UNKNOWN` reply is not evidence of a completed financial operation.

## Freshness rules

1. A public terminal state (`SUCCEEDED`, `FAILED`, `REVERSED`) is returned only when S3 has persisted the corresponding definitive result and all required ledger/compensation steps have completed.
2. An in-flight state remains non-final. A delayed, missing, out-of-order, duplicate, or ambiguous provider reply must never promote it to a terminal state.
3. When the applicable provider response deadline expires without a definitive result, the public result is `UNKNOWN` and `is_final=false`. The internal transfer state and audit trail remain intact; a timeout is not a payment failure.
4. Freshness deadlines are operation-specific (risk assessment, S2 ledger step, S5 external settlement). Do not introduce one global TTL: the providers have different processing and inquiry semantics. Deadlines must be configured from the agreed provider SLA and must not be inferred from Kafka delivery or HTTP request duration.
5. A later, validated inquiry result may resolve `UNKNOWN` to a definitive state only through the same idempotent state-transition path used for normal provider results. Reject stale/out-of-order results and preserve the first accepted terminal decision.

## Inquiry behavior

- Customer GET is read-only. It must not enqueue Hold, Capture, Release, Reverse, Execute, or any other financial command.
- Reconciliation/inquiry is a separate internal operation, bounded by the provider's agreed retry/backoff policy and deduplicated by the original transfer/ledger operation identity. It must not create a new payment operation or use a new financial idempotency identity.
- S2 inquiry is represented in `asyncapi/asyncS2.yaml`; S5 inquiry is represented in `asyncapi/asyncS5.yaml`. These schemas describe the intended request/reply shapes, not proof that the runtime adapters are complete.
- Current S3 handling records S2 `InquireLedgerOperationResult.v3` but deliberately does not apply it to transfer state. The current S5 result service handles `ExecuteExternalTransferResult.v3`; it does not yet consume/apply `InquireExternalTransferResult.v3`. Therefore automatic provider inquiry must remain disabled until both adapters validate identity, correlation, immutable transfer facts, result ordering, and state-transition semantics end to end.
- Until that integration exists, the API serves the last persisted S3 state and never fabricates a refreshed result. Non-final/ambiguous states remain non-final.

## Data exposure

Only the allowlisted public status and reason code are returned. Never expose provider payloads, raw error messages, risk scores/decisions, operation IDs, Kafka metadata, SQL details, or stack traces. A provider error is mapped to a customer reason only through an explicit allowlist; unknown codes map to no public reason code.

## Implementation notes

- `Transfer.updatedAt` is the persisted S3 update timestamp and backs `last_updated_at`.
- S2 `UNKNOWN` and `PENDING` replies are recorded/audited without being treated as a successful or failed ledger effect.
- S5 `UNKNOWN` and `PENDING` replies keep the transfer non-terminal; S5 `ACCEPTED`/`PROCESSING` is not settlement. For external transfers, S5 `SETTLED` still requires S2 Capture confirmation before S3 marks the transfer `SETTLED`.
- Release confirmation and reversal confirmation remain distinct outcomes.

## Follow-up required before enabling automatic refresh

1. Implement S2 inquiry result application in the normal validated/idempotent result pipeline.
2. Implement S5 inquiry command publication and typed inquiry result application.
3. Add per-operation provider deadlines and bounded retry/backoff from the agreed S2/S5 SLAs.
4. Add tests for timeout-to-UNKNOWN, late definitive result, duplicate/out-of-order inquiry results, and no financial command from customer GET.

This policy intentionally keeps automatic refresh off until those prerequisites are implemented; returning an unverified provider snapshot would be less safe than returning the last persisted S3 state.
