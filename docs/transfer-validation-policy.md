# S3 transfer request validation policy (KAN-21)

Status: agreed implementation baseline for KAN-9. This document records S3 input validation and error-response rules. It does not replace provider-owned business decisions.

## 1. Accepted request shape

- `amount` is required, expressed in IRR, and must be a positive integer in the signed 64-bit range (`1` through `9223372036854775807`). Decimal JSON values (including `100.0`), zero, negative values, and values outside this range are invalid.
- `currency` is required and must be exactly `IRR`.
- `source_account_number` is required and must contain 10–12 ASCII digits (`0`–`9`).
- Exactly one destination must be supplied:
  - `dest_account_number`: 10–12 ASCII digits for an internal transfer; or
  - `dest_iban`: `IR` followed by exactly 24 ASCII digits for an external transfer.
- Supplying both destination fields or neither destination field is invalid.
- An internal transfer whose source and destination account numbers are equal is invalid.

## 2. Validation and side-effect boundary

1. Validate the HTTP request before invoking the transfer orchestration flow.
2. Repeat the business-invariant validation in the service layer so non-HTTP callers cannot bypass it.
3. A validation failure must happen before any call to S1/S2/S4/S5 and before creating or persisting a transfer, transfer event, or outbox message.
4. S3 validates request shape and basic field formats only. It must not infer account ownership, account status, customer eligibility, or transfer limits.

## 3. Validation error response (GEN-06)

- HTTP status: `400 Bad Request`.
- Content-Type: `application/problem+json`.
- Public error code: `VALIDATION_ERROR`.
- The response follows the Problem schema in `openapi/Payment.yaml`: `type`, `title`, `status`, `code`, `detail`, and `correlation_id` are required. `errors` may identify individual invalid fields.
- Do not use `ERROR_VALIDATION`; it is not the canonical GEN-06 code.

Example:

```json
{
  "type": "https://errors.labbank.example/validation-error",
  "title": "Validation error",
  "status": 400,
  "code": "VALIDATION_ERROR",
  "detail": "Invalid or incomplete transfer request",
  "correlation_id": "0192a7e5-3b0d-7c55-9a51-0c7e2b1d8f40",
  "errors": [
    {
      "field": "amount",
      "message": "Must be a positive signed 64-bit integer"
    }
  ]
}
```

The correlation ID above is an example only; runtime responses must use the actual request correlation ID.

## 4. Neighbor-service responsibility boundaries

- S1 is authoritative for account ownership, account status, customer authorization/identity, and the configured daily transfer limit (`source.limit`). S3 sums today's outgoing non-failed/non-rejected/non-reversed transfers (UTC day window) for `source.account_id` and rejects transfers exceeding `source.limit` with `403 FORBIDDEN`. Coordinate with S4 so two services do not apply conflicting daily caps.
- S1 transport failures and invalid upstream responses are dependency failures, not `VALIDATION_ERROR`.
- MOD-97 IBAN checksum validation and bank-code classification are not finalized by this task. Implement them only against the provider-approved S5 contract in the external-transfer work (KAN-12).
- S3 must not interpret a Kafka/HTTP acceptance from S5 as proof of final settlement.

## 5. Scope of KAN-21

This task documents and aligns the policy and Problem Details example. Runtime validation, exception mapping, and automated validation tests are implemented in the dependent KAN-22, KAN-23, and KAN-24 tasks respectively.
