> **NOT IMPLEMENTED — 2026-12-17 provider agreement.** S1 confirmed that
> `POST /api/v1/auth/service-token` and
> `POST /api/v1/accounts/transfer-recheck` are not part of the project
> contract and will not be implemented. S4's asynchronous callback does not
> carry a customer credential, and S3 never stores customer tokens; therefore
> S3 cannot safely obtain a new customer token or call transfer-check when the
> callback arrives. The agreed flow relies on the successful S1 Transfer Check
> performed before creating the transfer. No post-review revalidation is
> claimed. This proposal is retained only for traceability.
>
# S1 → S3 Post-Review Transfer Revalidation Contract

Status: **S3 consumer decision, 2026-12-07**. The S1 team must implement this provider contract before S3 enables `S1_RECHECK_ENABLED`.

## 1. Purpose and security boundary

A real S4 `REVIEW` case can remain pending for hours. The customer's original S1 access token may expire while the operator reviews the transfer. S3 must not retain that token, reuse it after expiry, or trust the earlier account-check result as proof of current account state.

After S4 sends a valid final `APPROVE`, and before S3 creates any S2/S5 financial command, S3 revalidates the transfer through a dedicated OAuth2 service identity issued by S1.

This service identity is distinct from:
- the S1 customer access token used at transfer creation;
- the S1 Owner JWT used for S3 Owner-scoped APIs;
- the S4 service-account token used by S3 for outbound risk assessments;
- the S4 callback JWT used by S4 to notify S3.

## 2. OAuth2 Client Credentials

S1 provisions a dedicated confidential client:
- `client_id=s3-payment-service`
- a cryptographically random client secret with at least 32 bytes, held in a secret manager and rotated out of band;
- no interactive user identity, no refresh token, no customer scope;
- the only granted scope is `accounts.transfer:recheck`.

S3 requests an access token:

`POST /api/v1/auth/service-token`

TLS is mandatory outside local development. S3 authenticates using HTTP Basic with the client id and secret and sends:

```text
grant_type=client_credentials
scope=accounts.transfer:recheck
```

S1 returns:

```json
{
  "access_token": "<RS256 JWT>",
  "token_type": "Bearer",
  "expires_in": 300,
  "scope": "accounts.transfer:recheck"
}
```

The JWT profile:
- RS256 only; RSA private key is controlled by S1.
- `iss=labbank-s1-acc`
- `aud=labbank-s1-acc-api`
- `sub=s3-payment-service`
- `client_id=s3-payment-service`
- `token_use=s1_service`
- `scope=accounts.transfer:recheck`
- required `iat`, `exp`, and UUID `jti`
- maximum lifetime 300 seconds.

S3 caches this token in memory only and refreshes it at least 30 seconds before expiry. It never writes the token to PostgreSQL, events, logs, traces, metrics labels or exception messages.

## 3. Current account revalidation endpoint

`POST /api/v1/accounts/transfer-recheck`

Authorization:

`Authorization: Bearer <S1 service token>`

The service token must be issued to `s3-payment-service` and contain the exact recheck scope.

### Request

```json
{
  "transaction_id": "0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b",
  "owner_id": "0192f5a0-5555-7aaa-8bbb-0123456789ab",
  "transfer_type": "INTERNAL",
  "source_account_id": "0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11",
  "destination_account_id": "0192a7e5-1c2d-7a90-8b33-4d6e9f0a1b22",
  "destination_iban": null,
  "amount": 2500000,
  "currency": "IRR"
}
```

For `EXTERNAL`, `destination_account_id` is null and `destination_iban` contains the Iranian IBAN.

S1 must not trust the supplied `owner_id`. It must derive the source account's actual owner from its own database and compare that owner with the requested owner id. S1 then checks:
- source account exists and is currently ACTIVE;
- source owner exists and is currently ACTIVE;
- source account still belongs to the supplied owner id;
- current transfer limit and currency;
- for an internal transfer, destination account exists, is ACTIVE, and its owner is ACTIVE;
- for an external transfer, an unrecognized destination is allowed, but if S1 recognizes a LabBank destination it must be active.

### Response

Every HTTP 200 response includes the facts S3 needs to verify; do not omit fields when `eligible=false`.

```json
{
  "transaction_id": "0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b",
  "eligible": true,
  "reason_code": "OK",
  "checked_at": "2026-12-07T12:00:00Z",
  "source": {
    "account_id": "0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11",
    "owner_id": "0192f5a0-5555-7aaa-8bbb-0123456789ab",
    "active": true,
    "owner_active": true,
    "limit": { "amount": 50000000, "currency": "IRR" }
  },
  "destination": {
    "found": true,
    "account_id": "0192a7e5-1c2d-7a90-8b33-4d6e9f0a1b22",
    "active": true,
    "owner_active": true
  }
}
```

For a not-found external destination, all destination fields other than `found` are null:

```json
{
  "found": false,
  "account_id": null,
  "active": null,
  "owner_active": null
}
```

Allowed reason codes:
- `OK`
- `SOURCE_ACCOUNT_INACTIVE`
- `SOURCE_OWNER_INACTIVE`
- `DESTINATION_NOT_FOUND`
- `DESTINATION_INACTIVE`
- `DESTINATION_OWNER_INACTIVE`
- `TRANSFER_LIMIT_EXCEEDED`
- `OWNER_MISMATCH`
- `ACCOUNT_REVALIDATION_FAILED`

`checked_at` is the UTC time S1 performed the checks. S3 only accepts a response no older than 30 seconds and no more than 30 seconds in the future.

## 4. S3 processing semantics

- A callback decision other than `APPROVE` does not trigger revalidation.
- For an actual `RISK_MANUAL_REVIEW` row with matching initial S4 `decision_id` and an unexpired review deadline, S3 calls S1 **before** starting the transaction that applies the callback.
- If S1 returns `eligible=true` and every returned account/owner id matches the persisted transfer, S3 may apply the S4 approval and allow the Saga to proceed to its normal S2 hold stage.
- A definitive `eligible=false` response is recorded as `S1_TRANSFER_REVALIDATION_REJECTED` and the transfer becomes `RISK_REJECTED`. No S2/S5 financial command is created.
- An owner mismatch is a definitive denial, not an infrastructure retry.
- Token endpoint failure, 401/403 after the one permitted token refresh, transfer-recheck timeout/5xx, incomplete response, stale timestamp, or contradictory identity facts return `503 application/problem+json`. No callback decision or transfer state is committed; S4 retries the same delivery id/payload and S3 rechecks.
- The S1 call occurs outside a DB transaction and row lock. After the call, S3 opens a short DB transaction, locks the transfer, and verifies that the version observed before the call is unchanged. If it changed, S3 returns retryable `503` without recording the callback.
- S3 does not store a customer token or service access token in the transfer, review decision, outbox, event payload or audit record.
- Timeout/UNKNOWN for the initial S4 risk assessment remains separate from an actual human-review case (ADR-0005).

## 5. Retry and operations

- S3 obtains a new service token when the cached token is within 30 seconds of expiry.
- A 401 from the recheck resource endpoint invalidates the cached token, obtains one replacement token, and retries the read-only request once.
- All HTTP timeouts are bounded by `S1_RECHECK_CONNECT_TIMEOUT_MS` and `S1_RECHECK_READ_TIMEOUT_MS`.
- Retries use the same transaction context and correlation id. No financial operation is queued by the recheck client.
- Production enablement requires S1's deployed token endpoint, scoped client, transfer-recheck endpoint and the associated CI/contract tests.

## 6. S3 configuration

- `S1_RECHECK_ENABLED`: defaults to `false`; if S3 Owner authentication is enabled while this is false, APPROVE callbacks fail closed with 503.
- `S1_RECHECK_CLIENT_ID`: provisioned client id, expected `s3-payment-service`.
- `S1_RECHECK_CLIENT_SECRET`: secret manager injection only; never committed.
- `S1_RECHECK_CONNECT_TIMEOUT_MS`: defaults to 500 ms.
- `S1_RECHECK_READ_TIMEOUT_MS`: defaults to 2000 ms.
