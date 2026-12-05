# ADR-0003: S4-RSK First-Contract REST integration exception

- Date: 1405/09/14
- Status: Accepted for S4 contract integration; S4 callback authentication profile pending confirmation
- Deciders: S3-PAY implementation team
- Related: ADR-0001, S4-RSK First-Contract OpenAPI 1.1.0, US-07, KAN-25, KAN-27

## Context

ADR-0001 selected Kafka as the default inter-service transport for the S3
orchestration saga. The S4-RSK team has now supplied its provider
First-Contract OpenAPI 1.1.0 and the S3-PAY consumer-side callback draft.
Those documents define the concrete S4 integration as HTTP:

- S3 obtains a service JWT from S4 at `POST /api/v1/auth/token/`.
- S3 posts an initial assessment to `POST /api/v1/risk-assessments`.
- S4 returns an immutable initial `APPROVE`, `REVIEW` or `REJECT` decision.
- For initial `REVIEW`, S4 creates a manual-review queue item and asynchronously
  calls the S3 callback after an operator decides `APPROVE` or `REJECT`.
- S4 exposes `GET /api/v1/risk-assessments/{decision_id}` for reading the
  immutable initial assessment. It does not expose a polling endpoint for the
  final operator outcome; final outcomes are delivered through US-07.

The new S4 contract does not define the callback JWT signature algorithm,
audience, key distribution/rotation, or the configuration name for S3's
callback URL. These remain explicit integration questions for S4.

## Decision

**S4-RSK is a documented REST exception to ADR-0001.** S3-PAY must use the
S4 provider OpenAPI 1.1.0 for the initial risk request and the HTTP callback
contract in `openapi/neighbors/s3_pay.yaml` for the final human decision.

This exception is limited to S4. It does not change the transport decision for
S1, S2 or S5 and does not imply a general move back to REST for the Saga.

The initial risk request is persisted in the S3 transactional outbox. The
outbox dispatcher calls S4 using a stable UUID Idempotency-Key so a successful
S4 response can be replayed safely if S3 fails before committing the result.
S3 uses only real account UUIDs returned by S1; it must not synthesize account
identifiers from Sheba/account-number values.

The final S4 callback is processed over HTTP by
`POST /api/v1/transfers/{transaction_id}/risk-decision`. S3 validates the
path/body transaction identity, original S4 assessment decision ID, delivery
idempotency key and service JWT. Delivery receipt, final decision and transfer
state transition are committed atomically. Duplicate deliveries do not apply
twice. Late or conflicting decisions are retained for audit and never revive
an expired or terminal transfer. An early callback that races the local commit
of the initial S4 response receives a retryable 503.

## Consequences

- S4's old Kafka `AssessRisk` / `AssessmentResult` path is disabled by default
  and must not run concurrently with the REST First-Contract.
- S4's manual-review Kafka event proposal is superseded for the provider
  contract supplied in OpenAPI 1.1.0. The historical proposal is retained for
  traceability, not as the active transport contract.
- S3 service-to-S4 credentials are distinct from customer S1 access tokens
  and from S3 owner authentication.
- S4 access tokens last five minutes; S4 refresh tokens rotate and must be
  replaced atomically.
- Production callback authentication is fail-closed. S3's current implementation
  supports a proposed HS256 profile with issuer `labbank-s4-rsk`, audience
  `s3-payment-service` and a shared secret of at least 32 bytes. S4 must
  explicitly confirm this profile or provide an alternative before enabling it.
- S4 must configure its outbound delivery relay to call the internal S3 URL
  in `openapi/neighbors/s3_pay.yaml` and reuse its delivery_id on retries.

## Open items for S4 confirmation

1. Outbound callback JWT algorithm (HS256 vs asymmetric/JWKS), issuer, audience,
   token TTL, key distribution, rotation and revocation.
2. Whether S4 can issue a dedicated callback token with audience
   `s3-payment-service`.
3. S4's callback destination URL setting and whether delivery retries non-2xx
   responses, especially 503 and 409.
4. Confirmation that callback `decision_id` is the original assessment ID and
   `Idempotency-Key` is the stable `delivery_id` UUIDv7.
5. Confirmation that callback reasons are non-empty and contain the operator
   decision reason in the S3 draft shape.
