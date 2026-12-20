# S3-PAY Production Readiness

This checklist is a deployment gate. A successful image build or CI smoke test does not mean that S3 is production-ready.

## Required transport and identity settings

| Dependency | Required production setting | Gate |
|---|---|---|
| S1 customer identity and transfer-check | `S1_BASE_URL=https://...` and `S1_ALLOW_INSECURE_HTTP=false` | S3 rejects non-loopback HTTP unless the development-only override is explicitly enabled. Do not enable that override in a shared or production deployment. |
| S4 initial risk assessment | `S4_RSK_BASE_URL=https://...`, an active S4 service account in the provider-approved `payment_service` group, `S4_RSK_USERNAME`, and `S4_RSK_PASSWORD` injected from a secret manager | S4 credentials are separate from customer JWTs and S3 Owner JWT material. Do not place real credentials in tracked files, Compose defaults, or CI logs. |
| S4 manual-review callback | `S4_CALLBACK_JWKS_URI=https://...` pointing to the provider-published callback-specific JWKS | The JWKS must contain the active RS256 verification key and the callback JWT must satisfy the agreed issuer, audience, subject, token-use, expiry, and key-id rules. Missing/invalid JWKS is intentionally fail-closed and causes callbacks to return 503. |
| S2 REST adapter (only if selected) | `S2_TRANSPORT=REST`, an HTTPS provider URL, and a valid least-privilege S3 service token | S3 must not receive `ledger.reverse`; that capability belongs to S6. Kafka remains the default until S2/S3/S6 acceptance is complete. |

The only permitted HTTP overrides are for loopback or isolated local test stubs. `S1_ALLOW_INSECURE_HTTP` and `S4_RSK_ALLOW_INSECURE_HTTP` must remain false in shared, staging, and production environments.

## S1 provider gate

- Confirm the production HTTPS origin and certificate chain for the S1 `/api/v1/auth/me` and `/api/v1/accounts/transfer-check` endpoints.
- Preserve the S1 transfer-check 1.1.0 response requirements, including `source.owner_id`, source status/limit, and destination-found semantics.
- Do not enable S1 Owner JWT validation (`S3_AUTH_ENABLED`) until the provider's production JWKS, issuer/audience, expiry and key-rotation behavior are confirmed.
- Do not enable post-review revalidation (`S1_RECHECK_ENABLED`) until the service-token identity and transfer-recheck contract are deployed and jointly tested.

## S4 provider gate

- Obtain the exact S4 HTTPS service origin, service-account username, and a secret-manager-backed password. The provider must confirm that the account is active and belongs to `payment_service`.
- Obtain the callback-specific HTTPS JWKS URL and public-key rotation procedure from S4. Do not substitute S1 keys, a shared HMAC secret, or a token-controlled JWKS URL.
- Verify a complete automatic decision and a manual-review callback against the deployed S4 provider, including a key rotation test and an invalid-signature rejection test.
- Verify outbox retry/recovery and the transfer state machine after S4 unavailability; do not mark a transfer as settled before the required S2/S4 decisions have completed.

## Release and operational gates

- Activate `SPRING_PROFILES_ACTIVE=production` only in the actual production deployment after all provider values above are present. The production-only startup validator rejects HTTP S1/S4/JWKS URLs, development insecure-HTTP overrides, and missing S4 service-account credentials. Do not activate that profile in local stub tests.
- Run Backend tests, Frontend lint/unit/build, OpenAPI/AsyncAPI validation, Docker build, integration tests, and the production-like deployment smoke test on the exact release commit.
- Apply Flyway migrations against a disposable copy of the previous schema; verify forward migration and documented rollback/recovery. The Session 11 performance Compose overlay is local-only and must never be deployed.
- Confirm PostgreSQL backups and restore test, Kafka topic/retention/replication settings, secret-manager delivery, TLS trust roots, log redaction, alerting, resource limits, and database connection-pool capacity.
- Validate `/health` and `/ready` behind the actual deployment ingress. A process being healthy does not prove that S1/S4 callbacks, service credentials, or Saga completion are operational.
- Build the semantic image tag only from the reviewed release commit; record the immutable registry digest. Update only the S3 line in the platform version manifest, then require the platform `verify` workflow and provider/TA approval before rollout.

## Current known blockers (do not waive)

1. The current platform Compose environment identifies itself as staging and runs a single Kafka broker with `PLAINTEXT` listeners and replication factors of one. This is neither broker HA nor encrypted broker transport; production requires an approved multi-node/managed Kafka deployment with TLS/SASL and production replication/ISR settings.
2. The platform deployment configuration supplies S1 as an internal HTTP URL. That is rejected by S3's default security policy. The platform/provider must supply an HTTPS endpoint or a reviewed TLS termination arrangement.
3. The platform configuration does not supply the exact S4 service-account username and does not supply a callback-specific S4 JWKS URI. These values must come from S4; they must not be guessed.
4. No end-to-end production-like S1/S4 callback test, full Saga completion test, backup/restore evidence for the target database, or provider-approved production smoke evidence has been recorded for this release.
5. Session 11's 20 RPS / 500,000-row benchmark and its before/after evidence are separate from CI's 5 RPS smoke test and remain mandatory for the assignment.

A deployment is not approved while any required gate above is open. Do not bypass these gates by enabling insecure HTTP, disabling callback signature verification, using placeholder credentials, or treating a CI smoke result as end-to-end acceptance.
