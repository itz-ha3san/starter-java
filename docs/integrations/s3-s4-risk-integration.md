# S3-PAY ↔ S4-RSK HTTP integration guide

## Contract files

- `openapi/neighbors/s4_rsk-provider.yaml`: full, unmodified copy of the exact S4-RSK First-Contract OpenAPI 1.1.0 supplied by the S4 team.
- `openapi/neighbors/s4_rsk.yaml`: concise S3 consumer view of only the S4 operations S3 calls.
- `openapi/neighbors/s3_pay.yaml`: S3's US-07 callback endpoint called by S4.
- The S4 repository remains the provider's operational source of truth; the full copy here preserves the agreed version used for this integration.
- ADR-0003 defines this specific S4 REST exception to ADR-0001. S1/S2/S5 transport is unchanged.

## Initial assessment: S3 → S4

1. S3 receives the customer's S1 Bearer token and source/destination Sheba.
2. S3 calls S1 `POST /api/v1/accounts/transfer-check`; S1 validates the token owns the source account and returns actual account UUIDs, active flags and source limit.
3. For INTERNAL transfers, both accounts must exist and be active; S3 sends source and destination account UUIDs to S4.
4. For EXTERNAL transfers, S1 may return destination.found=false. S3 still validates source ownership/activity/limit and sends `destination_iban` to S4 without a destination_account_id.
5. S3 persists transfer and REST assessment outbox row atomically.
6. Outbox worker obtains/rotates S4 service JWT and posts `/api/v1/risk-assessments`, using the stable outbox UUID as Idempotency-Key and the transfer correlation ID in X-Correlation-ID.
7. S3 stores the initial immutable S4 decision. APPROVE → HOLDING, REJECT → RISK_REJECTED, REVIEW → RISK_MANUAL_REVIEW with an S3-owned deadline. No money movement is started by the callback/assessment adapters themselves.

S4 service-account configuration:
- `S4_RSK_BASE_URL=http://risk:8084`
- `S4_RSK_USERNAME`
- `S4_RSK_PASSWORD`

The service identity must be active and member of S4's `payment_service` group. Access tokens live five minutes; refresh tokens rotate after every successful refresh.

## Final manual decision: S4 → S3

S4 calls the S3 endpoint only for transfers whose initial S4 assessment decision was REVIEW. Initial APPROVE/REJECT decisions do not produce a callback.

S3 callback URL in the internal Docker staging network:

```text
http://payment:8083/api/v1/transfers/{transaction_id}/risk-decision
```

Required headers:
- `Authorization: Bearer <S4 callback service JWT>`
- `Idempotency-Key: <S4 delivery_id UUIDv7>` (the same value on all retries of the same delivery)
- `X-Correlation-ID: <original assessment correlation ID>`

Required JSON body:

```json
{
  "decision_id": "S4 initial assessment decision_id",
  "transaction_id": "S3 transfer UUID",
  "decision": "APPROVE",
  "evaluated_at": "2026-12-05T10:15:00Z",
  "reasons": [
    {
      "code": "MANUAL_APPROVE",
      "message": "Operator approved the transfer after manual review"
    }
  ]
}
```

The decision value must be exactly APPROVE or REJECT. decision_id is the original S4 assessment ID; it is not delivery_id. transaction_id must match both the path and the original S3 transfer. delivery_id belongs in Idempotency-Key.

S3 responses:
- 200: accepted, or identical delivery already processed; do not retry.
- 400: malformed payload/header; fix the request.
- 401: missing/invalid callback JWT.
- 404: unknown S3 transaction.
- 409: decision is late/conflicting or delivery ID was reused with a different body; do not retry automatically.
- 503: initial S4 result is not yet committed locally or callback authentication is not configured; retry with the same delivery_id and same body.

After a valid APPROVE, S3 records the final decision and moves the transfer to RISK_APPROVED. The downstream Saga must then issue the S2 HoldFunds command before moving the transfer to HOLDING. This callback does not issue HoldFunds, CaptureFunds, ExecuteTransfer or settlement commands. A valid REJECT moves the transfer to RISK_REJECTED.

## Security profile still requiring confirmation

The S4 provider OpenAPI requires Bearer JWT but does not define the JWT profile used by S4's outbound callback. The current S3 code implements a fail-closed proposed HS256 profile:
- issuer: `labbank-s4-rsk`
- audience: `s3-payment-service`
- minimum shared-secret length: 32 bytes

S4 must confirm these fields and how the secret is provisioned/rotated, or supply a public-key/JWKS verification contract. Do not populate production callback secrets until the confirmation is received.

S3→S4 login credentials and S4→S3 callback JWT verification are different credentials and must not be conflated.
