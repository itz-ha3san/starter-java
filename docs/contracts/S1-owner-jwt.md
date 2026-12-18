> **SUPERSEDED — 2026-12-17.** Do not implement the Owner JWT/JWKS or
> `/auth/s3-owner-token` design below. S1 confirmed that these endpoints are
> outside the agreed project contract. The active design is documented in
> [S1 Customer Token Contract 1.1.0](S1-customer-token-contract-1.1.0.md):
> S3 sends the S1-issued Customer Access Token as its sole inbound Bearer
> credential, validates it with S1 `GET /api/v1/auth/me`, and forwards it to
> `POST /api/v1/accounts/transfer-check`. This file remains for decision
> history only.
>
# S1 → S3 Owner JWT and Customer Token Contract

Status: **S3 architectural decision, 2026-12-07.** This document is the consumer-side contract S3 requires from S1. It supersedes the earlier HS256/shared-secret proposal.

## 1. Two distinct credentials

S1 issues two credentials with different purposes:

1. **Customer access token** — proves the customer to S1. It is used only for S1's account transfer-check operation.
2. **S3 Owner JWT** — proves the owner identity to S3. It is used by S3 Owner-scoped APIs and is never forwarded to S1 as the customer credential.

The credentials must not be interchangeable and must not share signing keys or audiences.

## 2. Owner JWT profile (S1 issues; S3 validates)

- JWS algorithm: **RS256 only** (RSA PKCS#1 v1.5 with SHA-256).
- RSA signing key: at least 2048 bits. S1 owns the private key; S3 receives only public keys.
- Protected header: `typ=JWT`, `alg=RS256`, and required `kid`. Reject `none`, HS256, other algorithms, `crit`, and token-supplied key locations/keys such as `jku`, `x5u`, or `jwk`.
- Exact issuer: `labbank-s1-acc`.
- Exact audience: `labbank-s3-pay`.
- Required claims:
  - `iss`: `labbank-s1-acc`
  - `aud`: `labbank-s3-pay`
  - `sub`: canonical owner UUID
  - `owner_id`: same canonical UUID as `sub`
  - `token_use`: `s3_owner`
  - `iat`: NumericDate in Unix seconds
  - `exp`: NumericDate in Unix seconds, strictly later than `iat`
  - `jti`: unique UUID per issued token
- Optional claim: `nbf`, NumericDate in Unix seconds.
- Maximum token lifetime: **300 seconds**. S3 allows at most **30 seconds** of clock skew.
- No customer PII, account number, or account secret is placed in this token.

## 3. S1 public key distribution

S1 publishes a standard JWKS document at:

`GET /.well-known/jwks.json`

Each signing key contains `kty=RSA`, `use=sig`, `alg=RS256`, a unique `kid`, and base64url-encoded `n` and `e`. S3 pins the JWKS URI in configuration; it never follows a URI supplied by a JWT.

S1 stores the private key in KMS or a secret manager. For rotation, S1 publishes the new public key before signing with it and retains the previous public key until every token signed by it has expired plus the 30-second clock-skew allowance. S3 fetches the configured JWKS URI over HTTPS in non-local environments, caches keys for 300 seconds, and performs one immediate refresh on an unknown `kid` when the cache is fresh. Forced unknown-kid refreshes are globally throttled to one request per five seconds to prevent random-kid amplification. A failed refresh fails closed; no token is accepted merely because its payload can be decoded.

## 4. Owner token issuance

S1 exposes:

`POST /api/v1/auth/s3-owner-token`

The caller authenticates to this endpoint with its existing S1 customer access token. S1 validates the customer, resolves the stable owner UUID, and returns a short-lived Owner JWT:

```json
{
  "access_token": "<RS256 JWT>",
  "token_type": "Bearer",
  "expires_in": 300
}
```

No refresh token is issued for the S3 Owner JWT. The client obtains a replacement by presenting a still-valid customer access token to the same token-exchange endpoint. This exchange must not accept an owner ID supplied by the client.

## 5. S3 inbound API contract

For every Owner-scoped endpoint, including `GET /transfers`, `GET /transfers/{id}`, `GET /transfers/{id}/events`, and `GET /customer/transfers/{id}/status`:

`Authorization: Bearer <S1 Owner JWT>`

For `POST /api/v1/transfers`, S3 additionally requires:

`X-S1-Customer-Token: <raw S1 customer access token>`

The custom header contains the raw token without a `Bearer ` prefix. S3 forwards it to S1 as the standard downstream header `Authorization: Bearer <customer access token>`. S3 uses the inbound Authorization header only for Owner authentication. Read APIs do not require `X-S1-Customer-Token`.

Both headers are credentials: ingress/access logs, tracing, error reporting, and application logs must redact them. They must never be copied into events, database fields, metrics labels, or exception messages.

## 6. Bind the two credentials before creating a transfer

S1's successful transfer-check response must include `source.owner_id` (UUID), in addition to the existing `source.account_id`, `source.active`, and `source.limit`.

S1 continues to validate that the customer access token owns the source account. S3 compares the returned `source.owner_id` with the `owner_id` in the already-validated Owner JWT. If the values differ, S3 rejects the request before inserting a transfer, creating an outbox message, or calling S4/S2/S5.

A successful 200 response that omits or malforms `source.owner_id` is an upstream contract failure and fails closed. S1's existing check order is unchanged: source missing → 404 without further checks; invalid customer token for source → 401; destination missing → 200 with `destination.found=false` and source details; destination present → 200 with destination status and ID.

## 7. S3 configuration

- `S3_AUTH_ENABLED`: owner authentication switch; defaults to false for local development only.
- `S1_OWNER_JWKS_URI`: pinned S1 JWKS URL.
- `S1_OWNER_JWT_ISSUER`: exact expected issuer; default `labbank-s1-acc`.
- `S1_OWNER_JWT_AUDIENCE`: exact expected audience; default `labbank-s3-pay`.
- `S1_OWNER_JWKS_CACHE_SECONDS`: JWKS cache lifetime; default 300.
- `S1_OWNER_JWT_CLOCK_SKEW_SECONDS`: clock tolerance; default 30 and must not exceed 30.

There is no shared HS256 secret between S1 and S3. S3 must not possess S1's private signing key.

## 8. Independence from other services

This Owner JWT is not an S4 service token, not an S2 credential, and not the customer access token. S4 callback authentication uses its own issuer, audience, JWKS URI, and key set under a separate contract. No service reuses another service's private key or audience.
