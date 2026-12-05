# S3 Resilience Policy — Session 09

This document describes the S3 implementation on the feature/session-09-resilience-events branch. S3 currently uses HTTP REST for S1 transfer-check and S4-RSK, and the transactional outbox/Kafka for S2 ledger commands and S5 external-settlement commands. The Session 09 S5 HTTP callback is a consumer-side proposal until S5 confirms its callback URL and authentication policy.

## 1. Outbound dependency inventory

| Target | Operation / purpose | Transport | Timeout / deadline | Retry policy and safe replay | Final failure behavior |
|---|---|---|---|---|---|
| S1 | POST /api/v1/accounts/transfer-check — validate ownership, account eligibility, limits and internal destination | HTTP | S1_CONNECT_TIMEOUT_MS = 500 ms; S1_READ_TIMEOUT_MS = 2,000 ms | No automatic retry. Current S1 transfer-check contract does not accept Idempotency-Key. Retrying this POST would violate Session 09. | Network/read timeout maps to RFC 9457 504 UPSTREAM_TIMEOUT. Other unavailable/upstream errors map to 503 SERVICE_UNAVAILABLE. No transfer is created before this check succeeds. |
| S4-RSK | POST /api/v1/auth/token/ — obtain S3 service-account JWT | HTTP | S4_RSK_CONNECT_TIMEOUT_MS = 500 ms; S4_RSK_READ_TIMEOUT_MS = 2,000 ms | No automatic retry. Login has no contract idempotency key and may issue a new refresh-token pair. | Outbox delivery remains pending and is retried by the durable dispatcher. Credentials/tokens are never written to logs. |
| S4-RSK | POST /api/v1/auth/token/refresh/ — rotate service-account refresh token | HTTP | Same S4 client deadline: 500/2,000 ms by default | No automatic retry. S4 rotates refresh tokens; repeating a refresh after an ambiguous response may reuse an already-rotated token. A rejected access token can trigger one controlled refresh/re-auth path, not a blind retry loop. | Existing token pair is replaced atomically when a complete pair is returned. An incomplete pair clears local token state and fails closed. |
| S4-RSK | POST /api/v1/risk-assessments — initial decision | HTTP | Same S4 client deadline: 500/2,000 ms; max attempts S4_RSK_MAX_ATTEMPTS = 3 | Retry only connection/read failures and HTTP 429/502/503/504. The outbox row UUID is created once and reused as the exact S4 Idempotency-Key across attempts and dispatcher restarts. X-Correlation-ID is the transfer correlation ID. This is safe because S4's First-Contract accepts Idempotency-Key. | Outbox command is not dropped. It returns to PENDING with full-jitter exponential delay capped at 300 seconds. REVIEW remains nonterminal and awaits the S4 manual-decision callback; it does not reserve funds. |
| S4-RSK | GET /api/v1/risk-assessments/{decision_id} — read immutable initial assessment | HTTP | Same S4 client deadline: 500/2,000 ms; max attempts 3 | Retry connection/read failures and 429/502/503/504. GET is read-only. | Unavailable/timeout is not interpreted as approval or rejection. Manual decision is delivered by callback, not polled from this endpoint. |
| S2-LDG | HoldFunds.v3, ExecuteInternalTransfer.v3, CaptureFunds.v3, ReleaseFunds.v3 | Kafka via transactional outbox | Producer request timeout S3_KAFKA_REQUEST_TIMEOUT_MS = 5,000 ms; delivery timeout S3_KAFKA_DELIVERY_TIMEOUT_MS = 10,000 ms; application wait S3_OUTBOX_KAFKA_SEND_TIMEOUT_MS = 12,000 ms | Kafka producer idempotence is enabled and each outbox step has a deterministic message ID/operation ID. Failed sends are re-queued with jitter and are never marked as a completed ledger effect. PENDING/UNKNOWN S2 results are not success or failure. | Durable outbox retries the command after broker return. A broker ACK is not HELD, CAPTURED or RELEASED. S3 changes financial state only after the typed S2 result. |
| S2-LDG | lab.s2.s3.event.operation-result.v3 — typed ledger result | Kafka consumer | Bounded by Kafka consumer/client configuration; DB application is transactional | At-least-once delivery is deduplicated by (consumer_name,message_id) in processed_messages. State change, audit event and next outbox step commit in one transaction. Kafka ACK happens after the transactional application method returns. | Duplicate messages are no-ops. UNKNOWN/PENDING do not transition to terminal states. A definitive hold rejection fails only when S2 states that no hold occurred. |
| S5-STL | ExecuteExternalTransfer.v3 command | Kafka via transactional outbox | Same bounded Kafka settings above | Deterministic outbox message ID and per-transfer S5 operation ID; at-least-once delivery is expected. | Once S2 confirms HELD, S3 writes the S5 command and transitions to CLEARING in one DB transaction; S5 response delay does not block the original request. A definitive failure enters COMPENSATING and queues S2 release. |
| S5-STL | ExecuteExternalTransferResult.v3 over existing Kafka result channel | Kafka consumer | Bounded by Kafka consumer/client configuration | Shared application service uses processed_events as the event inbox. | Duplicate result is a no-op; late result cannot change a terminal transfer. SETTLED from S5 queues S2 CaptureFunds; only S2 CAPTURED can produce the final S3 settled state. |
| S5-STL | Proposed POST /api/v1/webhooks/s5/settlement — Session 09 HTTP Webhook | HTTP inbound to S3 | S3 commits the inbox/effect transaction before returning 2xx; caller timeout/retry is pending S5 agreement | X-LabBank-Event-Id must equal envelope message_id and be reused with the exact body. Stored by (consumer_name,event_id) plus canonical payload SHA-256. | Exact duplicate returns 200 with DUPLICATE; conflicting event-ID reuse returns 409 IDEMPOTENCY_KEY_REUSED; unknown transfer 404; DB/commit failure must return retryable 503. Provider URL, auth, signature/key rotation, retry schedule and delivery timeout remain pending S5 approval. |

S3 has no outbound S6 dependency in the current transfer path. PostgreSQL is an internal transactional dependency and is not an HTTP neighbor. S4's inbound manual-review callback is documented separately in docs/integrations/s3-s4-risk-integration.md; it is not an outbound call from S3.

## 2. Shared HTTP retry semantics

OutboundHttpRetry is deliberately bounded to 1–3 attempts. It retries only ResourceAccessException (connection/read failure) and HTTP 429, 502, 503 or 504. Other 4xx responses are not retried. Full jitter is sampled up to 200 ms before the second attempt and up to 400 ms before the third attempt. Each application-level attempt writes a structured log with destination, attempt number, outcome/status, retryability and correlation ID.

Only S4 risk assessment and read-only GET use this helper. The S4 risk POST carries the same persisted Idempotency-Key on all attempts. The S1 transfer-check POST, S4 login POST and rotating refresh POST are not retried because their current contracts do not establish safe idempotent replay.

## 3. Durable outbox and consumer inbox

The transfer state, event audit and outbox command are written in one PostgreSQL transaction. A relay claims available rows with FOR UPDATE SKIP LOCKED and sends them outside the business transaction. After successful broker/HTTP acceptance it marks the row published. On failure it returns the row to PENDING with exponential full-jitter delay capped at five minutes. Financial commands are not auto-dropped after an arbitrary attempt count.

For S2, processed_messages(consumer_name,message_id) is written in the same transaction as result application. For S5, processed_events(consumer_name,event_id,transfer_id,payload_hash) is written in the same transaction as callback/result application. Both are append-only. A conflicting event identity is a protocol conflict; it must not be silently acknowledged as a duplicate.

## 4. Lifecycle invariants

- S4 APPROVE starts the S2 hold step; it does not itself reserve funds.
- S3 HOLDING means the HoldFunds command is durably queued. FUNDS_RESERVED is reached only after S2 says HELD.
- After S2 confirms HELD, S3 durably queues ExecuteExternalTransfer.v3 and enters CLEARING in the same DB transaction. A 10-second S5 delay therefore does not hold the create request open or leave the transfer in FUNDS_RESERVED.
- S5 ACCEPTED/PROCESSING keeps S3 in CLEARING, not COMPLETED.
- The first definitive S5 result (SETTLED or FAILED/REJECTED) is claimed once in append-only `s5_final_decisions`. A later distinct event with the same decision is a no-op; a contradictory/out-of-order final event is audited and ignored. This prevents one transfer from queueing both CaptureFunds and ReleaseFunds.
- S5 SETTLED queues S2 CaptureFunds. Only S2 CAPTURED finalizes the transfer.
- S5 FAILED/REJECTED queues S2 ReleaseFunds. S3 remains COMPENSATING until S2 confirms RELEASED.
- S2/S5 UNKNOWN or PENDING is not proof of failure. No automatic release, resubmission as a new transfer, or approval follows an unknown outcome.
- A terminal transfer is immutable to late/reordered Webhook events.

## 5. Code and automated fault-injection tests

| Concern | Implementation | Automated test |
|---|---|---|
| Retry bounds/status allow-list/jitter/timeout classification | src/main/java/edu/softwarelab/starter/integration/OutboundHttpRetry.java | OutboundHttpRetryTest |
| S1 has bounded timeouts and no unsafe retry | integration/s1/S1AccountClient.java | S1TransferAccountCheckServiceTest.delayedS1TransferCheckTimesOutWithinConfiguredBoundAndIsNotReplayed — WireMock delays 3,000 ms; configured read timeout is 350 ms; assertion is under 1,200 ms and exactly one POST |
| S4 503 recovery with the same idempotency identity | integration/s4/S4RiskAssessmentClient.java | S4RiskAssessmentClientTest.retriesTransientAssessmentWithTheSameIdempotencyKeyAndCorrelationId |
| S2 hold/unknown/duplicate/internal/compensation flows | service/S2SettlementResultService.java | S2SettlementResultServiceTest |
| S5 duplicate, out-of-order, capture/release behavior | service/S5SettlementResultService.java | S5SettlementResultServiceTest |
| Frontend same-key retry, 503/504 unknown outcome and status mapping | frontend/src/App.tsx | frontend/src/App.test.tsx |

## 6. Contract acceptance gates

asyncapi/asyncS2.yaml and asyncapi/asyncS5.yaml in this repository are draft/proposed contracts, not provider sign-off. The S5 HTTP receiver is a Session 09 consumer-side proposal in openapi/neighbors/s5_stl.yaml. Before production exposure, S5 must confirm callback target, authentication/signature, secret distribution and rotation, event ID rules, timeout and retry policy. S2 must confirm the proposed Hold/Capture/Release command and result shapes/topic names. Do not treat this implementation as provider acceptance.
