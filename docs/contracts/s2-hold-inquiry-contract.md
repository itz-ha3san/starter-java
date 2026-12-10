# KAN-30 — S2 Hold and Inquiry contract baseline

**Status: S3-side contract baseline; not provider-approved.**  
**Jira:** KAN-30 (parent: KAN-11)  
**Scope:** identify the canonical reservation reference, document the currently evidenced Hold request/result, and define the safe Inquiry boundary without treating a proposal as an approved provider contract.

This document reconciles the S2 materials currently present in `main`. It deliberately distinguishes provider-documented REST behavior, the legacy `api.txt` sketch, the proposed Kafka v3 schema, and the S3 adapter implementation. A final provider contract requires an explicit S2 sign-off against the exact wire version and examples below.

## 1. Sources and their authority

| Source | What it says | Status / limitation |
|---|---|---|
| `api.txt` (S2 section) | `POST /api/v1/ldg/hold` accepts `src_account_id`, `amount`, `transaction_id`; `POST /api/v1/ldg/inquiry` accepts `transaction_id`. | Legacy interface sketch. It gives only HTTP status codes; no response body, hold reference, error-code catalogue, or Inquiry response schema. |
| S2 design `LB-PMO-SPEC-001-T v1.0`, as referenced by ADR-0004 and KAN-104 | REST `POST /api/v1/holds`, `GET /api/v1/holds/{holdId}`, release/capture by hold ID, reverse by entry ID. Create Hold returns `hold_id`. | Referenced provider-design source; exact revision/sign-off still needs confirmation. |\n| `docs/contracts/source/OpenApi_LedgerAndInventory.yaml` (OpenAPI 3.1.0, version 1.0.0) | Supplied S2 REST contract: Hold resource, `hold_id`, Hold lookup, Release, Capture, journal entries and reversals. | Source artifact supplied on 2026-12-10 and committed verbatim. It states no authentication is required in this version. No authoritative transaction/operation Inquiry endpoint is defined. Provider ownership/sign-off is not encoded in the file. |
| `src/main/java/.../S2RestHoldClient.java` | Implements only `POST /api/v1/holds`, with stable idempotency and correlation headers; validates a 201 response containing `hold_id`. | S3 adapter foundation, not evidence that the provider deployed or approved the contract. It is not connected to production Saga dispatch and does not persist `hold_id`. |
| `asyncapi/asyncS2.yaml` v0.4.0 | Proposes Kafka v3 commands/results, including `InquireLedgerOperation` and typed result with `data.state`. | Explicitly PROPOSED. KAN-70 completed schema/parser work but states that result bodies and Inquiry state semantics still need S2 approval. |
| ADR-0004 | Proposes keeping Kafka and REST adapters, with one mutually-exclusive transport per deployment; Kafka remains the default until a final team decision. | Proposed ADR; does not supersede accepted ADR-0001 or constitute S2 approval. |

## 2. Canonical identifiers

The identifiers have different owners and must not be substituted for one another:

| Identifier | Created by | Meaning | Persistence/use |
|---|---|---|---|
| `transaction_id` | S3 | Stable business transfer identifier for the whole Saga. | Persist before the first financial command; unchanged across Hold, execution, Inquiry, and results. |
| `hold_id` | S2 (REST contract) | Identifier of the specific reservation resource created by Hold. | Persist durably with the transfer before any later REST operation; use this exact value for `GET /holds/{holdId}`, Release, and Capture. |
| `entry_id` | S2 (REST contract) | Identifier of a posted ledger entry. | Persist when returned by the posting operation; Reverse must reference the original entry, not merely the transfer ID. |
| `operation_id` | S3 (Kafka v3 proposal) | Stable idempotency identity for one logical Saga step. | Same value for retries of that step; a different step gets a different operation ID. |
| `message_id` | S3/S2 message producer | Identity of one command/result envelope. | A replay of the same stored message preserves it; result `causation_id` refers to the command message. |
| `correlation_id` | S3 | Trace identity for the whole transfer. | Propagate unchanged through each request/result. |

**Decision for S3 persistence:** `transaction_id` remains the canonical transfer key. It is not a substitute for `hold_id` or `entry_id`. For REST, store `hold_id` separately and never derive it from `transaction_id`. The current `S2RestHoldClient` returns the Hold ID to its caller but no durable persistence mapping is yet implemented; that belongs to the implementation work, not this contract record.

## 3. REST Hold baseline (newer S2 design)

The following is the shape currently implemented by the S3 adapter and described by the S2 design referenced in ADR-0004. Treat it as a **baseline to confirm**, not a provider sign-off.

### Create Hold

`POST /api/v1/holds`

Headers:
- `Content-Type: application/json`
- `Idempotency-Key: {transaction_id}:hold`
- `X-Correlation-ID: {correlation_id}`

Request body used by the S3 adapter:
```json
{
  "account_id": "S1-resolved-account-uuid",
  "amount": { "amount": 2500000, "currency": "IRR" },
  "transfer_id": "S3-transaction-uuid",
  "expires_in_seconds": 900
}
```

Expected successful response used by the adapter (`201 Created`):
```json
{
  "hold_id": "S2-hold-uuid",
  "status": "ACTIVE",
  "amount": { "amount": 2500000, "currency": "IRR" },
  "expires_at": "2026-12-07T10:15:00Z"
}
```

S3 must validate that `hold_id`, status, amount/currency, and expiry are present and consistent with the request. A 201 response that is incomplete or inconsistent is **UNKNOWN**, not a safe rejection: S2 may already have created the reservation.

### Low balance and validation rejection

The supplied OpenAPI defines `422` with machine-readable `code: INSUFFICIENT_FUNDS` (Problem Details), in addition to `ACCOUNT_BLOCKED`. This resolves the missing stable insufficient-funds code in the earlier legacy sketch. However, the Hold operation does not explicitly state that an `INSUFFICIENT_FUNDS` response guarantees no Hold was created; obtain that no-effect guarantee before treating the response as a definitive rejection.

Until that catalogue is confirmed:
- a documented, definitive validation/business rejection may be surfaced as rejected only when S2 guarantees no financial effect;
- transport errors, timeouts, 408, 429, 5xx, malformed 201, and any response whose effect is ambiguous remain UNKNOWN;
- authentication failures are configuration/security failures, not insufficient balance;
- a retry of the same logical Hold must reuse the exact idempotency key and logical payload.

### Subsequent REST operations

The newer design referenced by ADR-0004 names:
- `GET /api/v1/holds/{holdId}`
- `POST /api/v1/holds/{holdId}/release`
- `POST /api/v1/holds/{holdId}/capture`
- `POST /api/v1/journal-entries/{entryId}/reverse`

The supplied OpenAPI now documents request/response schemas for Hold, Hold lookup, Release, Capture, and Reverse, including `entry_id` on Capture. KAN-104 must consume these shapes only after the provider confirms that this exact OpenAPI revision is the active contract. Do not infer undocumented semantics beyond the supplied schemas.

## 4. Inquiry and timeout semantics

There are two distinct inquiry concepts in the available sources:

### REST Hold lookup

`GET /api/v1/holds/{holdId}` can identify the state of that Hold resource. It is useful when S3 has already durably stored `hold_id`.

It is **not sufficient evidence** that a later Capture or Reverse completed. A Hold may be ACTIVE/RELEASED/CAPTURED while a separate posting or reversal operation needs its own authoritative result. Never infer successful transfer settlement from the existence of a Hold or from a successful Hold lookup.

### Kafka v3 ledger-operation inquiry (proposal)

The supplied REST OpenAPI defines `GET /api/v1/holds/{holdId}` only for the Hold resource; it does not define an authoritative transaction-wide or operation-level Inquiry endpoint. The proposed AsyncAPI defines:
- command `InquireLedgerOperation.v3` on `lab.s3.s2.command.operation.inquire.v3`;
- result `InquireLedgerOperationResult.v3` on the shared result topic;
- envelope identifiers including `transaction_id`, `correlation_id`, `operation_id`, and `causation_id`;
- proposed `data.state` values: `NOT_STARTED`, `HELD`, `INTERNAL_TRANSFERRED`, `CAPTURED`, `RELEASED`, `REVERSED`, `UNKNOWN`.

The AsyncAPI file explicitly says `api.txt` does not specify the Inquiry response body and that S2 must approve these state names and semantics. KAN-70 records that schema validation is complete but provider approval and financial behavior are not. Therefore this is not yet an authoritative, provider-approved Inquiry contract.

### Safe behavior for all transports

| Observation | S3 interpretation | Allowed action |
|---|---|---|
| Definitive Hold success with matching reference | Hold exists | Persist `hold_id`; continue only according to the agreed Saga order. |
| Definitive business rejection guaranteed to have no effect | Hold not created | Mark the Hold step rejected; no Release is needed. |
| Timeout, connection loss, 5xx, malformed response, UNKNOWN/PENDING | Financial effect cannot be proven either way | Keep non-final; reconcile the same operation. Do not create a new Hold or send Release/Reverse based only on timeout. |
| Inquiry says `HELD` | Hold exists | Continue only if this is an authoritative result tied to the same transfer/operation. |
| Inquiry says `NOT_STARTED` | No operation exists only if S2 guarantees an authoritative, consistent lookup | Retry may be considered with the same idempotency identity, never a new business operation. |
| Inquiry says `UNKNOWN` or query itself times out | Still unresolved | Remain UNKNOWN/non-final; no financial mutation. |
| Hold lookup says RELEASED/CAPTURED | Hold resource reached that state | Does not by itself prove a separate transfer posting or reversal outcome. |

A timeout is an observation about communication, not proof that S2 did not execute the command. Kafka broker acknowledgement is likewise not a financial result.

## 5. Conflicts that must be resolved in the signed provider contract

1. **Legacy vs newer REST paths:** `api.txt` uses `/api/v1/ldg/hold` and transaction_id-only Release/Capture/Inquiry; the newer design uses `/api/v1/holds` and resource IDs such as `hold_id` and `entry_id`. S2 must identify the active version and migration/deprecation policy.
2. **Hold reference:** confirm that `hold_id` is the authoritative reference for Release/Capture and that the same ID is returned on idempotent replay.
3. **Insufficient funds:** `422 INSUFFICIENT_FUNDS` is now defined in the supplied OpenAPI; S2 must still guarantee that this response means no Hold was created.
4. **Idempotency:** the supplied OpenAPI specifies at least 24-hour retention, same-key/same-body replay, same-key/different-body `409 IDEMPOTENCY_KEY_REUSED`, one Hold per `transfer_id`, and conflict for a different account/amount under another key. Exact key scope and provider confirmation remain open.
5. **Inquiry:** define an authoritative query for the entire transaction and for each operation; specify consistency/read-after-write guarantees and all state values. A Hold-only GET is not enough for Capture/Reverse ambiguity.
6. **Security:** the supplied OpenAPI explicitly says no authentication is required in this version. This is a material production security gap; define service-to-service authentication, TLS, credential distribution/rotation, and authorization scope before any production REST activation.
7. **Timeouts/retries:** publish provider SLA, rate limits, retry guidance, and whether 429/5xx can occur after a mutation has committed.
8. **Wire examples:** supply complete request/response/problem examples for Hold, Hold lookup, Release, Capture, Reverse, and Inquiry.

## 6. Implementation boundaries

- **KAN-30:** own this cross-source reconciliation and obtain S2 confirmation of the exact Hold/Inquiry contract and the canonical reference rules.
- **KAN-31:** implement Hold dispatch and durable persistence of the S2 `hold_id` only after the chosen transport and schema are approved.
- **KAN-32:** implement definitive rejection and ambiguous/timeout recovery without unsafe compensation.
- **KAN-33:** prove idempotency, concurrency, retries, and timeout behavior.
- **KAN-104:** owns the REST adapter and dual-transport implementation; it must not activate REST before authentication and authoritative Inquiry are complete.
- Kafka remains the production default until the team explicitly approves a mutually-exclusive transport selection and all REST blockers are closed.

## 7. Acceptance checklist for KAN-30

- [x] Distinguish S3 `transaction_id` from S2 REST `hold_id` and ledger `entry_id`.
- [x] Record the Hold request/201 response currently used by the S3 adapter.
- [x] Record the legacy `api.txt` conflict and the proposed Kafka Inquiry schema.
- [x] Define conservative UNKNOWN/timeout behavior and prohibit blind retries/new operations.
- [ ] Attach or link the authoritative S2 PDF/spec revision and record S2 owner approval for the exact Hold/Inquiry wire contract.
- [ ] Confirm insufficient-funds error code and no-effect guarantee.
- [ ] Confirm authoritative transaction/operation Inquiry semantics, including consistency guarantees.
- [ ] Confirm idempotency scope/retention and Hold ID behavior on duplicate requests.

**This PR documents the evidence and safe S3-side baseline. It does not claim that the unresolved provider decisions are approved, and it does not enable REST dispatch or change runtime behavior.**
\n\n## 8. Supplied OpenAPI evidence (2026-12-10)\n\nThe full source artifact is preserved verbatim at `docs/contracts/source/OpenApi_LedgerAndInventory.yaml`. It is syntactically valid OpenAPI 3.1.0 (`info.version: 1.0.0`) and defines 17 paths. It confirms the REST resource model (`hold_id` for Hold operations and `entry_id` for reversal), the `422 INSUFFICIENT_FUNDS` problem code, and at-least-24-hour idempotency retention with same-key replay semantics.\n\nThis source does **not** close KAN-30 by itself: it explicitly states that no authentication is required in this version; it has no transaction-wide/operation-level Inquiry endpoint; and it does not explicitly guarantee that `422 INSUFFICIENT_FUNDS` means no Hold was created. Its upload is evidence of a supplied contract document, not proof of provider approval or production deployment. Kafka therefore remains the production default, and REST must remain inactive until security and authoritative Inquiry are resolved.\n