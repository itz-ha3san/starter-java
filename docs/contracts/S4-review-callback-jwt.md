# S4 → S3 Human-Review Callback JWT Contract

Status: **S3 consumer security decision, 2026-12-07**. The S4 team must implement this issuer profile before production callbacks are enabled.

## 1. Dedicated callback identity

S4 issues a purpose-specific callback JWT. It is not the S4 service-account access token that S3 obtains for outbound risk-assessment API calls. It is not the S1 Owner JWT or S1 customer access token.

The callback JWT is accepted only by:

`POST /api/v1/transfers/{transaction_id}/risk-decision`

No other S3 endpoint accepts this token.

## 2. Signing profile

- JWS algorithm: **RS256 only**.
- RSA private key: at least 2048 bits; generated and retained by S4 in KMS/Secret Manager. S3 must never receive the private key.
- Protected header: `typ=JWT`, `alg=RS256`, required unique `kid`.
- Reject `none`, HS256, other algorithms, `crit`, and token-supplied key locations/material such as `jku`, `x5u`, or `jwk`.
- S4 publishes public signing keys in a dedicated JWKS document at:

  `GET /.well-known/jwks-s3-callback.json`

- Each JWK must contain `kty=RSA`, `use=sig`, `alg=RS256`, `kid`, base64url `n` and `e`. RSA modulus length is 2048–4096 bits. If `key_ops` is supplied, it must be exactly `["verify"]`.
- S3 pins `S4_CALLBACK_JWKS_URI` in deployment configuration. It never follows redirects and never fetches a key URI supplied by a JWT.
- S3 caches JWKS for 300 seconds. A fresh-cache unknown `kid` causes one immediate refresh; random-kid forced refresh is throttled to one request per five seconds. JWKS outage fails closed with 503, not 401.
- Non-local JWKS must use HTTPS. HTTP is allowed only for local development hosts.

## 3. Required JWT claims

| Claim | Required value |
|---|---|
| `iss` | `labbank-s4-rsk` |
| `aud` | exactly `labbank-s3-pay-callback` (string or a single-element array) |
| `sub` | `s4-review-service` |
| `token_use` | `s4_review_callback` |
| `iat` | NumericDate, Unix seconds |
| `exp` | NumericDate, Unix seconds, strictly later than `iat` |
| `jti` | canonical UUID, unique per issued JWT |
| `nbf` | optional NumericDate, Unix seconds |

Maximum token lifetime is 300 seconds. S3 allows at most 30 seconds of clock skew. S4 should issue the token immediately before delivering the callback and retry the callback with the same delivery ID and payload; it may obtain a fresh callback token for each HTTP retry.

The JWT must not contain customer PII, account numbers, transfer payloads, operator notes, or financial data.

## 4. Key rotation

S4 publishes a new public JWK before using the matching private key to sign any callback JWT. S4 retains the previous public key until every callback JWT signed by it has expired plus the 30-second clock-skew allowance. `kid` values are never reused for different key material.

## 5. Strict separation from other trust domains

- **S4 callback JWT:** `aud=labbank-s3-pay-callback`, `token_use=s4_review_callback`, dedicated S4 callback key set.
- **S3 → S4 service token:** audience and token use are for S4's inbound risk-assessment API only; it is not accepted by the callback receiver.
- **S1 Owner JWT:** `aud=labbank-s3-pay`, `token_use=s3_owner`, signed with a different S1-owned key set.
- **S1 customer token:** customer identity for S1 account operations; never accepted as an S3 callback identity.

No private key, shared signing secret, or audience is reused between S1, S3 outbound client credentials, or the S4 callback identity.

## 6. S3 response behavior

- Missing, malformed, wrongly signed, expired, wrong issuer/audience/subject/token_use, unknown kid, or otherwise invalid callback JWT: `401 application/problem+json`.
- Missing/invalid S4 callback JWKS configuration or unavailable JWKS provider: `503 application/problem+json`; S4 must retry delivery.
- Valid token but callback payload conflicts with the original transaction/decision, delivery idempotency, or deadline: normal callback conflict behavior (409).
- A valid callback token does not itself authorize a financial operation. S3 applies only the validated human decision and the Saga continues through separate S1/S2 controls.

## 7. S3 configuration

- `S4_CALLBACK_JWKS_URI`: pinned S4 callback JWKS endpoint.
- `S4_CALLBACK_JWKS_CACHE_SECONDS`: defaults to 300.
- `S4_CALLBACK_JWKS_CONNECT_TIMEOUT_MS` / `S4_CALLBACK_JWKS_READ_TIMEOUT_MS`: bounded HTTP timeouts.
- `S4_CALLBACK_JWT_ISSUER`: defaults to `labbank-s4-rsk`.
- `S4_CALLBACK_JWT_AUDIENCE`: defaults to `labbank-s3-pay-callback`.
- `S4_CALLBACK_JWT_SUBJECT`: defaults to `s4-review-service`.
- `S4_CALLBACK_JWT_CLOCK_SKEW_SECONDS`: defaults to 30 and cannot exceed 30.

The former `S4_CALLBACK_JWT_SECRET` and `s4.callback.jwt-secret` configuration are removed. A shared HS256 secret is not part of this contract.
