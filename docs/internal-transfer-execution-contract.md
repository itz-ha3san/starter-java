# Internal transfer execution contract (KAN-16)

## Status and scope

This document defines the S3 orchestration sequence for an internal LabBank transfer. It is an S3 workflow contract, not evidence that a proposed S2 wire contract has been deployed or provider-approved.

## 1. Service boundaries and active integrations

- **S1** is authoritative for account facts, eligibility, and canonical account IDs. The current production path uses the S1 account-check client; the proposed S1 AsyncAPI v2 is not the active runtime contract.
- **S4** owns the risk decision. The current production risk path uses the S4 REST First-Contract. The deprecated S4 AsyncAPI file is not the contract for new orchestration.
- **S2** owns ledger-side atomicity, available-funds checks, holds, postings, and reversals. The proposed S2 Kafka v3 schema remains a proposal until its owner confirms it.
- **S3** owns the durable transfer record, workflow state, outbox publication, correlation, idempotency, and compensation decisions.

S3 must not calculate ledger balances, infer account identity from account-number patterns, or treat a request/command acknowledgement as proof of a financial effect.

## 2. Required sequence

1. **Validate request.** Validate source/destination, positive integer amount, currency, and idempotency key. A repeated key with identical canonical business data replays the original transfer; changed data with the same key is a conflict.
2. **Check accounts with S1.** For the internal path, call the active S1 account-check integration, validate both accounts are found and active and the amount is within source limits, then persist canonical account UUIDs returned by S1. This is not a funds reservation. Failure or ambiguity must not enqueue an S2 financial command.
3. **Persist transfer and S4 request.** Persist immutable transfer facts, initial state, audit event, and S4 assessment outbox request atomically. Do not report acceptance if this transaction fails.
4. **Wait for S4.** Only a validated, definitive `APPROVED` decision may advance to S2. `REJECTED` terminates before any hold/posting. A genuine manual review remains pending. Timeout, missing response, or ambiguity is non-final and must not trigger a hold.
5. **Reserve with S2 HoldFunds.** After approval, publish one logical HoldFunds operation using persisted transfer facts. Advance only after the matching durable result confirms `outcome=APPLIED` and `data.status=HELD`. A rejection is definitive only if S2 guarantees no hold was created. `PENDING`/`UNKNOWN` remains non-final.
6. **Execute internal ledger transfer.** Only after confirmed HELD, publish ExecuteInternalTransfer as a distinct logical S2 operation. S2 must atomically validate the active hold belongs to this transfer, write balanced debit/credit entries exactly once, and consume/settle the hold in the same ledger transaction. Success requires the matching typed result `outcome=APPLIED` and `data.status=INTERNAL_TRANSFERRED`.
7. **Finish on durable confirmation.** Record the validated result and advance to terminal success only after durable confirmation. Broker acknowledgement, outbox dispatch, or command publication is not proof of ledger movement.

## 3. Hold, ExecuteInternalTransfer, and Capture are distinct

The intended internal sequence is:

```text
S1 account check
  -> S4 risk APPROVED
  -> S2 HoldFunds (confirmed HELD)
  -> S2 ExecuteInternalTransfer
       (atomically consumes the active hold and posts balanced entries)
  -> confirmed INTERNAL_TRANSFERRED
  -> S3 terminal success
```

**Do not send CaptureFunds after a successful ExecuteInternalTransfer.** ExecuteInternalTransfer is intended to be the single internal posting step. Calling CaptureFunds as a second posting step risks charging the transfer twice.

CaptureFunds is not part of this internal-transfer sequence. ReleaseFunds frees an unused active hold; ReverseTransfer compensates an already-posted movement. They are not interchangeable.

This sequence is unsafe to enable until the S2 owner explicitly confirms that ExecuteInternalTransfer atomically consumes the active hold and posts the balanced entries. S3 must not issue both ExecuteInternalTransfer and CaptureFunds to work around an unclear provider contract.

## 4. Outcome and compensation rules

| Step | Definitive success | Definitive rejection | Pending / unknown / timeout |
|---|---|---|---|
| S1 account check | Continue to persist and assess risk | Reject before S2 financial command | Do not proceed to S2; resolve same request |
| S4 risk | APPROVED: continue to HoldFunds | REJECTED: terminal failure; no hold | Non-final; do not reserve |
| S2 HoldFunds | APPLIED + HELD: continue | Terminal only if S2 guarantees no hold effect | Reconcile same operation before retry or compensation |
| S2 ExecuteInternalTransfer | APPLIED + INTERNAL_TRANSFERRED: terminal success | Release only if S2 proves no posting and hold remains active | Do not release, capture, reverse, or create a new execute operation |

Additional rules:

- ReleaseFunds is only for an unused active hold. ReverseTransfer is only for a movement already posted.
- If ExecuteInternalTransfer is definitively rejected with proof that no posting occurred, S3 may release the active hold. A failed or unknown release keeps the transfer non-final.
- If a posting is confirmed and later compensation is required, use ReverseTransfer only under the S2-approved reversal contract; audit it as a separate financial effect.
- Never release a hold merely because ExecuteInternalTransfer timed out; it may still be executing or may already have posted.
- Never treat PENDING/UNKNOWN as REJECTED, APPLIED, or permission to create a fresh operation.
- A later authoritative inquiry may resolve an unknown outcome only through the same validated, idempotent result-processing path. Missing Kafka reply, consumer lag, or timeout does not prove NOT_STARTED.

## 5. Identity, ordering, and idempotency

- `transaction_id` is the persisted S3 transfer UUID and remains unchanged across S1/S4/S2 steps.
- Each distinct S2 logical operation (HoldFunds, ExecuteInternalTransfer, ReleaseFunds, ReverseTransfer, Inquiry) has its own `operation_id`.
- Retries/outbox replays of the same logical operation preserve operation_id and semantic payload. A genuinely new step gets a new operation_id.
- Each message has a `message_id`; consumers deduplicate deliveries. Results must match the expected transaction, operation, command type, producer, and causation message before changing state.
- S2 must bind idempotency identity to command type, transaction, and canonical business inputs, and enforce ledger-state uniqueness as well as message deduplication. Reusing an operation ID with changed inputs is rejected.
- Kafka ordering is only within one topic partition; it does not order commands across separate topics. S3 waits for the matching durable HoldFunds result before publishing ExecuteInternalTransfer, and S2 enforces hold/transfer state atomically under concurrency.
- The proposed S2 schema names account fields `src_account_id` and `dest_account_id`, while its contract rules describe decimal account numbers rather than S1 UUIDs. S3 must not forward S1 UUIDs into those fields. This mismatch remains unresolved until S2 confirms or corrects the schema.

## 6. Current implementation boundary and provider gates

The current TransferService performs the S1 account check before persistence and atomically persists the transfer with the S4 assessment outbox request. The production S2 HoldFunds -> ExecuteInternalTransfer progression is not yet implemented; it belongs to subsequent model/orchestration tasks (KAN-17 and KAN-19).

Before enabling the S2 sequence, the S2 contract owner must confirm:
1. Kafka v3 support and the deployed topic/schema version.
2. HoldFunds creates a durable active hold and returns the agreed typed result.
3. ExecuteInternalTransfer consumes that exact active hold and posts balanced entries atomically, without a second CaptureFunds posting.
4. Exact S2 account identifier semantics (account numbers versus canonical IDs).
5. Definitive rejection guarantees, pending/unknown behavior, authoritative inquiry semantics, and idempotency retention.

This document changes no AsyncAPI schema, provider API, database state, or runtime behavior. Those changes require separate scoped implementation tasks and provider-approved contracts.
