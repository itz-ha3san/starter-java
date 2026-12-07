# Internal transfer execution contract (KAN-16)

## Status and scope

This document defines the S3 orchestration sequence for an **internal LabBank transfer**. It is an S3 workflow decision and implementation contract; it does not claim that a proposed S2 wire contract has been deployed or provider-approved.

The contract covers the order of S1 account validation, S4 risk assessment, and S2 ledger operations. It also defines how S3 handles successful, rejected, pending, and unknown outcomes without creating a second financial effect.

## 1. Service boundaries

- **S1** is authoritative for account facts, eligibility, and canonical account IDs. In the current production API, S3 selects the internal path from the explicit `dest_account_number` request field (exactly one of internal account number or external IBAN is accepted); it must not infer the destination type from account-number patterns or manufacture canonical account IDs. The proposed AsyncAPI S1 v2 adds an authoritative `is_internal` response, but that is not the active runtime contract.
- **S4** makes the risk decision. S3 must not reserve or move funds until a definitive approval is received.
- **S2** owns ledger-side atomicity, available-funds checks, holds, postings, and reversals. S3 orchestrates the saga but does not calculate or simulate ledger balances.
- **S3** owns the durable transfer record, workflow state, outbox publication, correlation, idempotency, and compensation decisions.

The active code paths matter:
- The production create path calls `S1TransferAccountCheckService` / `S1AccountClient` before persisting the transfer. The standalone `asyncapi/asyncS1.yaml` v2 file is explicitly a proposed, unapproved draft and is **not** the current runtime contract.
- The production risk path persists the transfer and S4 assessment outbox entry in the same database transaction. `S4RiskAssessmentClient` uses the S4 REST First-Contract. `asyncapi/asyncS4.yaml` is marked deprecated legacy and must not be used for new internal-transfer orchestration.
- `asyncapi/asyncS2.yaml` describes a proposed S2 Kafka v3 contract. Its own approval section says that the provider must approve the wire shapes, state model, idempotency, authentication, and Kafka support before it is treated as executable.

## 2. Required sequence

The internal-transfer path is sequential. A later financial step is not published until S3 has validated and durably recorded the matching result of the previous step.

1. **Validate the request in S3.** Validate the source/destination details, positive integer amount, currency, and idempotency key. A repeated key with the same canonical request replays the original transfer; the same key with different business data is rejected as a conflict.
2. **Check accounts with S1.** For the internal request path, call the current S1 account-check client with the source and destination Sheba values; validate that both accounts are found and active and that the amount is within the source-account limit. Persist the canonical account UUIDs returned by S1. The check is not a funds reservation and does not move money. If it fails or is ambiguous, do not enqueue any S2 financial command.
3. **Persist the transfer and S4 request.** Persist the immutable transfer facts, initial state, audit event, and S4 outbox request atomically. Do not report the transfer as accepted if this transaction fails. The S4 request must use a stable idempotency key across retries.
4. **Wait for S4 risk decision.** Only a validated, definitive `APPROVED` decision may advance the internal-transfer saga to S2. A definitive `REJECTED` decision terminates before any hold or ledger posting. A real manual-review decision remains pending until the review is resolved. A timeout, missing response, or ambiguous S4 result is `UNKNOWN`/non-final and must not trigger a hold.
5. **Reserve funds with S2 HoldFunds.** After S4 approval, publish one logical HoldFunds operation using the persisted transfer facts. Wait for the matching durable S2 result. Advance only on `outcome=APPLIED` with `data.status=HELD`. A definitive rejection means no hold was created. `PENDING` or `UNKNOWN` is not a successful hold and must remain non-final.
6. **Execute the internal ledger transfer with S2.** Only after the hold is confirmed, publish ExecuteInternalTransfer as a distinct logical S2 operation. S2 must atomically validate that the hold is active and belongs to this transfer, write the balanced debit/credit ledger entries exactly once, and consume/settle that hold as part of the same ledger transaction. S3 waits for the matching typed result; `outcome=APPLIED` with `data.status=INTERNAL_TRANSFERRED` is the evidence that the internal ledger movement completed.
7. **Finish only after durable confirmation.** S3 records the validated result and advances the transfer to its successful terminal state. A Kafka broker acknowledgement, outbox dispatch, or command publication is not proof of a ledger effect.

## 3. Hold, internal transfer, and Capture are distinct

For the internal-transfer path, the intended relationship is:

```text
S1 account check
      |
S4 risk APPROVED
      |
S2 HoldFunds ── confirmed HELD
      |
S2 ExecuteInternalTransfer
      |           (atomically consumes the active hold
      |            and posts balanced debit/credit entries)
      |
confirmed INTERNAL_TRANSFERRED
      |
S3 terminal success
```

**Do not send CaptureFunds after a successful ExecuteInternalTransfer.** The proposed S2 contract defines ExecuteInternalTransfer as the operation that writes the balanced internal debit/credit entries and returns `INTERNAL_TRANSFERRED`; CaptureFunds is a separate operation that posts an active hold. Calling both as independent posting steps risks charging the same transfer twice.

CaptureFunds is therefore **not part of this internal-transfer sequence**. It belongs to a separately specified flow only where a prior hold is to be captured and the provider contract explicitly defines that capture as the one and only posting operation. The external-transfer workflow must define its own S5/Capture ordering; it must not be inferred from this internal-transfer contract.

The S2 provider contract must explicitly confirm that ExecuteInternalTransfer consumes the active hold atomically. If S2 cannot guarantee that behavior, this sequence is not safe to enable: the S2 contract must be revised to define one unambiguous posting operation before implementation. S3 must not compensate for an unclear provider contract by issuing both ExecuteInternalTransfer and CaptureFunds.

## 4. Outcome and compensation rules

| Step | Definitive success | Definitive rejection | Pending / unknown / timeout |
|---|---|---|---|
| S1 account check | Continue to persist the transfer and request risk assessment | Reject before any S2 financial command | Do not proceed to S2; resolve the S1 request outcome |
| S4 risk | `APPROVED`: continue to HoldFunds | `REJECTED`: terminal failure; no hold exists | Keep non-final; do not reserve funds |
| S2 HoldFunds | `APPLIED + HELD`: continue to ExecuteInternalTransfer | No hold was created; terminal failure is safe only when S2 guarantees no effect | Keep non-final; inquire/reconcile the same operation before retry or compensation |
| S2 ExecuteInternalTransfer | `APPLIED + INTERNAL_TRANSFERRED`: terminal success | If S2 guarantees no posting, issue ReleaseFunds for the confirmed active hold and finish only after Release is confirmed | Do not issue ReleaseFunds, CaptureFunds, ReverseTransfer, or a new Execute operation until the original operation is authoritatively resolved |

Additional rules:

- **Release vs Reverse:** ReleaseFunds frees an unused active hold and does not reverse a posted ledger movement. ReverseTransfer is compensation for an already-posted movement. Never substitute one for the other.
- If ExecuteInternalTransfer is definitively rejected with proof that no posting occurred, S3 may release the active hold. A failed or unknown Release keeps the transfer non-final.
- If a posting is confirmed and a later business failure requires compensation, use ReverseTransfer only under the S2-approved reversal contract. A confirmed reversal is a separate financial effect and must be audited.
- Never release a hold merely because ExecuteInternalTransfer timed out. The command may still be executing or may already have posted.
- Never treat `PENDING` or `UNKNOWN` as `REJECTED`, `APPLIED`, or permission to create a fresh operation.
- A later authoritative inquiry may resolve an unknown outcome only through the same validated, idempotent result-processing path. Do not infer `NOT_STARTED` from a missing Kafka reply, consumer lag, or timeout.

## 5. Identity, ordering, and idempotency

- `transaction_id` is the persisted S3 transfer UUID and remains unchanged across S1/S4/S2 steps.
- Each distinct S2 logical operation (HoldFunds, ExecuteInternalTransfer, ReleaseFunds, ReverseTransfer, or Inquiry) has its own `operation_id`.
- Retries and outbox replays of the same logical S2 operation preserve its `operation_id` and semantic payload. A genuinely new step gets a new `operation_id`.
- Each message has a `message_id`; consumers deduplicate delivered messages. Results must be correlated to the expected transaction, operation, command type, producer, and causation message before they can change transfer state.
- S2 must bind the idempotency identity to the command type, transaction, and canonical business inputs, and enforce ledger-state uniqueness as well as message deduplication. Reusing an operation ID with changed inputs is rejected.
- Kafka ordering is only within one topic partition. It does not order HoldFunds and ExecuteInternalTransfer across their separate topics. S3 must wait for the matching durable HoldFunds result before publishing ExecuteInternalTransfer; S2 must enforce hold/transfer state atomically under concurrency.
- The proposed S2 schema names its account fields `src_account_id` and `dest_account_id`, but its contract rules define their values as decimal account **numbers**, not S1 UUID account IDs. S3 must map the correct S2 identifiers and must not forward S1 UUIDs into those fields. This naming mismatch must remain explicit until S2 confirms or corrects the schema.

## 6. Current implementation boundary and follow-up

The current `TransferService` already performs the S1 account check before persistence and atomically persists the transfer with the S4 assessment outbox request. The current production path does not yet implement the S2 HoldFunds → ExecuteInternalTransfer progression; that work belongs to the subsequent model/orchestration tasks (KAN-17 and KAN-19).

Before enabling the S2 sequence, the S2 contract owner must confirm:
1. Kafka v3 support and the deployed topic/schema version.
2. That HoldFunds creates a durable active hold and returns the agreed typed result.
3. That ExecuteInternalTransfer consumes that exact active hold and posts the balanced debit/credit entries atomically, without requiring a second CaptureFunds posting.
4. The exact S2 account identifier semantics (account numbers versus canonical IDs).
5. Definitive rejection guarantees, pending/unknown behavior, inquiry semantics, and idempotency retention.

This document does not modify AsyncAPI schemas, provider APIs, database state, or runtime behavior. Those changes require their own scoped implementation tasks and provider-approved contracts.
