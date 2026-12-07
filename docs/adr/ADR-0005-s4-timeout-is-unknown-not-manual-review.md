# ADR-0005: Distinguish S4 assessment timeout from an actual manual review

- **Status:** Accepted by S3 on 2026-12-07
- **Scope:** KAN-28, KAN-29, KAN-10, KAN-96
- **Provider contract:** S4-RSK First-Contract OpenAPI 1.1.0

## Context

The S4 First-Contract defines an initial risk result of `APPROVE`, `REVIEW`, or `REJECT`. Only an explicit, persisted `REVIEW` result creates an OPEN item in S4's manual-review queue. S4 later sends the final operator decision for that initial assessment to S3 using the callback contract.

An HTTP timeout or missing response is not an S4 decision. S4 may have not received the request, may still be processing it, or may have persisted the result while the response was lost. In particular, there may be no S4 review queue item and no initial `decision_id` to which a callback can be bound.

The previous S3 timeout behavior changed `RISK_CHECKING` into `RISK_MANUAL_REVIEW` and created a review deadline. That fabricated a human-review state without evidence that S4 created a review case.

## Decision

1. **Only an explicit S4 `REVIEW` result creates `RISK_MANUAL_REVIEW`.** It must include the persisted S4 `decision_id`; S3 records the initial decision and its S3-owned review deadline.
2. **A timeout remains UNKNOWN while the transfer stays `RISK_CHECKING`.** S3 records one append-only `RISK_ASSESSMENT_TIMEOUT` observation with `review_created=false`, `financial_action=NONE`, and the same-idempotency-key outbox recovery action.
3. **The existing HTTP outbox owns retry.** It re-delivers the original S4 assessment using the original idempotency key and payload. No new assessment or financial command is created from the timeout observation.
4. **A delayed valid S4 result may still be applied** while the transfer remains `RISK_CHECKING`. A later explicit `REVIEW` creates a real review case/deadline; `APPROVE`/ `REJECT` follow their normal state transitions.
5. **Timeout never authorizes money movement.** Hold, capture, release, execution or settlement is prohibited until a valid S4 decision and all required S1/S2 checks permit it.
6. **Only real manual reviews expire.** The review-expiry scheduler selects `RISK_MANUAL_REVIEW` rows with a persisted S3-owned deadline. A timeout observation has no review deadline and is not included.
7. **Timeout observations are deduplicated** in the PostgreSQL claim query by excluding transfers that already have a `RISK_ASSESSMENT_TIMEOUT` event. This prevents a per-second scheduler from generating repeated audit events while the outbox continues retrying.

## Consequences

- A prolonged S4 outage leaves transfers visibly pending in `RISK_CHECKING` with an auditable timeout observation; they do not masquerade as real human reviews.
- The outbox retains the original idempotency key and keeps retrying. Operational monitoring should alert on old pending S4 outbox messages.
- Legacy records already in `RISK_MANUAL_REVIEW` without a valid initial S4 `decision_id` must be handled as UNKNOWN/operational review; they must never trigger a financial command.
- Revalidation after a real human APPROVE remains a separate S1 service-to-service requirement tracked by KAN-106.
