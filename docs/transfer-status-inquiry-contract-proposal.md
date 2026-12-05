# Customer transfer-status inquiry — mapping proposal (KAN-43)

> **Status: proposal only.** This document is a draft for S3 team review. It does not change the runtime API or establish new S1/S2/S4/S5 contracts. The final public status mapping and reason-code allowlist must be accepted before KAN-44 implements the customer endpoint.

## 1. Existing endpoint boundary

The current `GET /api/v1/transfers/{id}/status` implementation is in
`NeighborTransferStatusController`. It is explicitly a neighbor-facing,
read-only snapshot, currently does not authenticate the caller, and returns
the internal `TransferStatus` string. It is documented for Provider-side
integration and must not be treated as the customer status-inquiry API.

KAN-14 requires owner verification. Reusing the existing route without
changing its security boundary would expose a customer resource through an
unauthenticated endpoint. KAN-44 must resolve the route strategy before
implementation. Preferred safe option: keep the current neighbor contract
backward-compatible and introduce a distinct authenticated customer route.
If the team chooses to secure the existing route instead, neighbor callers
and their authentication contract must be migrated deliberately.

For every customer lookup, ownership must be checked in the repository query
(`id + authenticated owner_id`), not by loading a transfer by ID and checking
its owner afterwards. A missing ID and another customer's ID should produce
the same public not-found behavior to prevent resource enumeration.

## 2. Proposed public status model

The customer API should expose a small stable vocabulary, not the internal
Saga state machine:

| Public status | Meaning | Final? |
|---|---|---:|
| `PENDING` | Transfer is accepted or an operation is still being processed, including a confirmed compensation step in progress | No |
| `UNDER_REVIEW` | A real S4 human-review record exists and is waiting for a human decision | No |
| `UNKNOWN` | S3 cannot currently prove the latest outcome (for example, an upstream timeout or ambiguous delivery) | No |
| `SUCCEEDED` | The final settlement/capture outcome has been durably confirmed and recorded by S3 | Yes |
| `FAILED` | A terminal rejection/failure is confirmed and the required compensation is complete or no ledger mutation occurred | Yes |
| `REVERSED` | A previously posted financial movement was successfully reversed and that reversal is confirmed | Yes |

The `UNKNOWN` status is deliberately non-final. It must never be shown as
success or failure, and it must not trigger a new financial operation merely
because the customer queried the status.

## 3. Proposed internal-to-public mapping

| Current/planned S3 state | Proposed public status | Mapping rule |
|---|---|---|
| `PENDING` | `PENDING` | Transfer accepted; no final outcome exists |
| `RISK_CHECKING` | `PENDING` | Risk request is in progress |
| `HOLDING` | `PENDING` | Hold operation is in progress; do not infer that funds are held yet |
| `EXECUTING` | `PENDING` | Execute/settlement outcome is not yet final |
| `COMPENSATING` (planned in KAN-92) | `PENDING` | Release/reversal is in progress; must not be reported as final failure yet |
| `RISK_MANUAL_REVIEW` with a verified `review_id` from an actual `APPLIED + MANUAL_REVIEW` result | `UNDER_REVIEW` | The S4 review record must exist; a timeout alone is not sufficient |
| `RISK_MANUAL_REVIEW` without a verified review record, or an ambiguous/missing upstream result | `UNKNOWN` | Current state alone cannot distinguish a real human review from a timeout; more persisted state/metadata is required |
| `RISK_REJECTED` | `FAILED` | S4 rejection is definitive, provided no later financial step was initiated |
| `HOLD_FAILED` | `FAILED` only for a definitive S2 failure | An unknown/pending S2 response must remain `UNKNOWN`/non-final |
| `FAILED` | `FAILED` | Only if the state is terminal and any required compensation is resolved |
| `SETTLED` | `SUCCEEDED` | Only after the final S2/S5 result has been persisted by S3 |
| `REVERSED` | `REVERSED` | Only after a posted ledger movement has been successfully reversed |

### Compensation is not one public outcome

KAN-39 distinguishes a held-but-not-consumed balance (release the hold)
from an already posted transfer (reversal required). These must not be
collapsed into one label:

- While `COMPENSATING` is active, report `PENDING`.
- After a hold is definitively released and no ledger posting occurred, the
  transfer may become terminal `FAILED`.
- After a posted ledger movement is definitively reversed, report
  `REVERSED`.
- If Release/Reverse is still pending or its result is unknown, do not report
  `FAILED` or `REVERSED`.

The exact terminal transition and evidence required for each case must match
the S2-approved Release/Reverse/Inquiry contract and the V3 state machine.
This proposal does not invent those S2 response semantics.

## 4. Proposed response shape

Example only; exact route, field names and reason-code values require KAN-44
and team approval:

```json
{
  "id": "2c4b5314-a624-4a95-a103-b12362e74073",
  "amount": 2500000,
  "currency": "IRR",
  "status": "PENDING",
  "reason_code": "SETTLEMENT_PENDING",
  "is_final": false,
  "last_updated_at": "2026-12-05T10:00:00Z"
}
```

Recommended response fields:

- `id`: transfer UUID.
- `amount` and `currency`: original requested amount and currency.
- `status`: one value from the public model above.
- `reason_code`: optional allowlisted, customer-safe code; no arbitrary upstream
  text and no internal exception details.
- `is_final`: true only for `SUCCEEDED`, `FAILED` or `REVERSED`.
- `last_updated_at`: time of the last persisted S3 state update, not the time
  of the status query.

No `risk_score`, `risk_decision`, raw S2/S4/S5 payload, stack trace, SQL
exception, Kafka metadata, internal operation ID or secret should be exposed.

## 5. Reason codes and freshness

The reason-code list is intentionally not finalized here. It must be an
allowlist reviewed by the team and must describe only what the customer may
safely know. The UI should map codes to localized text; it must not display
raw exception messages or upstream response bodies.

S3's persisted transfer state is the response source of truth. Whether KAN-45
should perform a bounded refresh/inquiry when the record is stale, and the
freshness threshold for that action, remain open. A status GET must never
create a fresh payment operation. Any refresh must reuse the same stable
operation identity and follow the relevant S2/S5 Inquiry contract.

## 6. Unresolved decisions before KAN-44

1. **Route/security boundary:** preserve the unauthenticated neighbor endpoint
   and add a separate customer route, or deliberately migrate the neighbor
   endpoint to authentication.
2. **Real review vs timeout:** KAN-25/S4 must provide a stable `review_id` for
   an actual manual-review record. The current `RISK_MANUAL_REVIEW` state
   combines a real review with timeout and therefore cannot be mapped alone.
3. **Compensation terminality:** S2 must confirm the evidence that proves
   Release or Reverse completion. A successful Release is not necessarily a
   ledger reversal.
4. **Freshness:** KAN-45 and S2/S5 contract owners must agree when a persisted
   status is considered stale and whether a read may trigger Inquiry.
5. **Reason-code allowlist:** approve a customer-safe list; do not pass through
   free-text internal or upstream reasons.
6. **Unknown handling:** the team must ensure every ambiguous outcome remains
   non-final until reconciled.

## 7. Implementation boundary

- KAN-43 owns agreement on this mapping proposal.
- KAN-44 must use the authenticated owner from KAN-98 and an owner-scoped
  repository query from KAN-99; do not expose the current neighbor endpoint
  as a customer API without an explicit security decision.
- KAN-45 owns freshness and status-reconciliation policy; it must depend on
  confirmed S2/S5 inquiry semantics.
- KAN-46 must test other-owner access, unknown/missing IDs, delayed or
  ambiguous upstream outcomes, compensation pending, and all final states.
- The current TransferStatus enum and KAN-92 planned `COMPENSATING` state
  must be reconciled before the response schema is finalized.

Until the open decisions above are accepted, this file remains a proposal and
must not be treated as a production API contract.
