# Customer transfer status mapping

This mapping applies only to `GET /api/v1/customer/transfers/{id}/status`.
The neighbor-facing `GET /api/v1/transfers/{id}/status` continues to return
the internal S3 status unchanged.

| Internal S3 state | Customer status | Final? | Mapping rule |
|---|---|---:|---|
| `PENDING` | `PENDING` | No | Transfer was accepted and awaits risk assessment |
| `RISK_CHECKING` | `PENDING` | No | Initial S4 assessment is in progress |
| `RISK_APPROVED` | `PENDING` | No | S4 approved; Saga has not completed settlement |
| `RISK_REJECTED` | `FAILED` | Yes | S4 definitively rejected before funds were reserved |
| `RISK_MANUAL_REVIEW` | `UNDER_REVIEW` | No | Only when a matching S4 `REVIEW` decision and decision ID are persisted |
| `RISK_MANUAL_REVIEW` | `UNKNOWN` | No | No verified initial S4 `REVIEW` decision is available (for example, timeout/manual escalation) |
| `HOLDING` | `PENDING` | No | S2 HoldFunds command is queued; no confirmed hold result yet |
| `HOLD_FAILED` | `FAILED` | Yes | S2 definitively rejected HoldFunds; no funds were reserved |
| `FUNDS_RESERVED` | `PENDING` | No | S2 confirmed the hold; downstream transfer is not final |
| `CLEARING` | `PENDING` | No | S5 settlement is pending |
| `EXECUTING` | `PENDING` | No | Internal ledger execution is pending |
| `COMPENSATING` | `PENDING` | No | S3 is awaiting a definitive S2 Release result |
| `SETTLED` | `SUCCEEDED` | Yes | S2 confirmed capture or internal ledger completion |
| `FAILED` | `FAILED` | Yes | Terminal failure; required compensation, if any, has been confirmed |
| `REVERSED` | `REVERSED` | Yes | Reversal has been confirmed |

## Response invariants

- `is_final` is true only for `SUCCEEDED`, `FAILED`, and `REVERSED`.
- `UNKNOWN`, `UNDER_REVIEW`, and `PENDING` are never final.
- A manual-review state is not exposed as `UNDER_REVIEW` until S3 has persisted the matching initial S4 REVIEW decision ID. An unverified state remains `UNKNOWN`.
- A `COMPENSATING` transfer remains `PENDING`; a timeout or failed Release attempt must not be reported as terminal failure.
- `reason_code` is an allowlist, not the internal failure message. Currently only `REVIEW_EXPIRED` is exposed; raw internal error text is never returned.
- The customer endpoint is owner-scoped. A missing transfer and a transfer owned by another customer return the same 404 response.
