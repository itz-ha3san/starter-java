# KAN-110 — S2 REST as a whole-Saga transport

> **به‌روزرسانی v3.0.0 (2026-12-19):** انتخاب transport یکپارچه و pin شدن transport در هر transfer همچنان برقرار است. Kafka پیش‌فرض باقی می‌ماند. در شاخه REST، S3 فقط از توکن opaque با scopeهای ledger.holds و ledger.read استفاده می‌کند. Reverse دیگر عملیات S3 نیست؛ S6 آن را با ledger.reverse و approval انسانی انجام می‌دهد. reconciliation فقط‌خواندنی است و تا دریافت HTTPS/credential/پذیرش مشترک غیرفعال می‌ماند. جزئیات: [S2 v3 consumer contract](../contracts/S2-v3-consumer-contract.md).



## Decision and default

The transport is selected once, on the first RISK_APPROVED start of a transfer, by S2_TRANSPORT:

- KAFKA is the default and preserves the existing flow.
- REST selects the S2 REST branch for that transfer.

Migration V14 creates s2_transfer_transport and backfills existing transfers as KAFKA. New selections are write-once: a later process configured with the other value reads the already-persisted choice and must resume the original transport. An unset row is treated as Kafka for compatibility; the start path persists the configured value before dispatch.

The REST transport is not enabled by changing the old Hold-only flag. S2_REST_HOLD_ENABLED is removed; a Hold-only switch would allow the first Saga step to run over REST while later Capture/Release steps still ran over Kafka.

## Startup configuration guard

When `S2_TRANSPORT=REST`, S3 refuses to start if `S2_REST_SERVICE_TOKEN` is missing, blank, or padded with leading/trailing whitespace. Both REST clients also reject sending a configured token to a non-HTTPS endpoint (loopback HTTP remains available for local development). This is only a local configuration preflight: it does not prove that S2 v2 is deployed, that the provider OpenAPI matches, or that joint acceptance has completed. Those external gates remain KAN-112/KAN-113.

## REST internal transfer

1. The selected REST coordinator persists and sends Hold using the KAN-109 durable Hold operation repository.
2. A confirmed Hold advances the shared transfer state to FUNDS_RESERVED, then EXECUTING.
3. Capture is sent through S2RestMutationService; the exact operation key/body and target Hold ID are persisted before the HTTP request.
4. Only a validated Capture response (or its validated durable receipt during recovery) advances the transfer to SETTLED.
5. Provider-confirmed no-effect Capture rejection may enter COMPENSATING; only then is the persisted Hold released. An ambiguous result remains non-terminal and is reconciled with the same idempotency identity.

## REST external transfer

1. Hold uses REST.
2. After confirmed Hold, the existing S5 external-transfer instruction is written through the existing Kafka outbox and the transfer enters CLEARING. S5 remains Kafka; this change does not invent an S5 REST transport.
3. An S5 ACCEPTED, PROCESSING, UNKNOWN, PENDING, command REJECTED, or missing result does not trigger an S2 financial action.
4. When the existing S5 execution-result or authoritative inquiry path records the single immutable final decision:
   - SETTLED routes S2 Capture through REST.
   - FAILED from the authoritative S5 Inquiry path routes S2 Release through REST.
5. A rejected/ambiguous Capture after S5 has settled is recorded as stuck for reconciliation; the system does not release or reverse funds automatically.
6. A failed/ambiguous Release remains in COMPENSATING and recovery uses the same persisted key/body. A definitive Release rejection is excluded from automatic replay and requires reconciliation.

## Kafka isolation and recovery

- TransferSagaStepService commits the transport pin before invoking either starter.
- TransferSagaStepKafkaService retains the existing transactional Kafka Hold/outbox path.
- S2CommandPublisher rejects a Kafka S2 command for a REST-pinned transfer.
- SagaDriver skips REST-pinned work in HOLDING, EXECUTING and COMPENSATING repair loops.
- S2SettlementResultService ignores late Kafka S2 results for REST-pinned transfers.
- S5 webhook and inquiry consumers continue to persist their existing message inbox and final-decision records; for REST pins they do not enqueue S2 Kafka Capture/Release. The REST coordinator observes the committed final decision.
- The REST recovery scheduler scans pinned, non-terminal transfers. PENDING/UNKNOWN mutations are first reconciled by S2 operation Inquiry. An Inquiry 404 remains UNKNOWN and can only be followed by replay with the exact persisted identity; it is not treated as proof of no effect.

## Explicit non-goals and deployment gates

- No automatic Reverse trigger is added. The current S3 Saga has no verified business event that supplies the original posted journal-entry ID and a provider-approved reason for reversal. Reverse remains an adapter operation pending a separately specified business trigger.
- Kafka remains the default. Do not set S2_TRANSPORT=REST in a production rollout until the provider's complete, deployed OpenAPI v2 contract is confirmed (KAN-113), S2 deployment/migration/HTTPS/private token and joint S2/S3 acceptance are complete (KAN-112), and the KAN-110 CI/integration suite is green.
- S1 owner identity mismatch (KAN-111) remains independent.

## Validation scope

KAN-110 adds tests for the durable write-once selection/backfill, S5 final-decision gating, Kafka publisher/driver/result isolation, REST coordinator transitions, and S5 inquiry behavior for REST pins. Full validation is tracked in the KAN-110 pull request and must pass before this task is marked Done.
