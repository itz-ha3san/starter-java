# S1 → S3 Owner JWT Contract

Status: accepted provider contract, supplied on 2026-12-07.

## JWT profile

S1 issues an owner token for S3 owner-scoped APIs with:
- Authorization scheme: `Bearer`
- Signing algorithm: `HS256`
- Required claim: `owner_id`, a UUID string identifying a stable owner in S1
- Required time claim: `exp`, a Unix timestamp in seconds
- Optional time claim: `nbf`, a Unix timestamp in seconds

`iat` may be present but is not required by the contract. S3 does not use it as an authorization condition.

## Shared signing secret

S1 and S3 must receive the same dedicated secret for this integration. The secret must contain at least 32 bytes and must be injected through environment variables or a secret manager. It must never be committed to Git, included in public configuration, or written to logs.

## S3 validation requirements

S3 validates the Bearer header, JWT structure, HS256 algorithm, HMAC signature, expiration, optional not-before time, presence of the exact `owner_id` claim, and canonical UUID value. Missing, malformed, tampered, not-yet-valid, expired, or otherwise invalid tokens return `401 Unauthorized` with `application/problem+json`.

Invalid server-side secret configuration is a service configuration failure and must fail closed; it is not treated as an invalid caller token.

## Token separation

This token is only for identifying the owner in owner-scoped S3 APIs. It does not replace the customer Bearer token sent to S1 for `POST /transfers`. S4 tokens are independent and must not be accepted as S1 owner tokens.

## Configuration

- `S3_AUTH_ENABLED`: enables owner authentication; defaults to `false` for local development.
- `S3_JWT_SECRET`: the shared S1/S3 secret; required when authentication is enabled.

The owner claim name is deliberately fixed to `owner_id` and is not configurable, because it is part of the provider contract.
