# S3 Security Scan Record

Last updated: 2026-12-28

## Automated checks

The Security workflow runs two independent jobs for pull requests and pushes to main:

1. **Gitleaks** — checks every reachable Git ref/history (checkout uses fetch-depth 0; scanner uses git log --all).
2. **Trivy dependency scan** — scans the repository filesystem for Maven and npm dependency vulnerabilities, failing on HIGH and CRITICAL findings.

Workflow: .github/workflows/security.yml

## Secret scan exceptions

| Fingerprint | Location | Reason | Decision date |
|---|---|---|---|
| de53f66cb6be8570a7a5ee6174c602ccfea25e91:src/test/java/edu/softwarelab/starter/security/WebhookSignatureTest.java:generic-api-key:64 | WebhookSignatureTest | Synthetic public HMAC test vector required for deterministic cross-team contract testing. | 2026-12-28 |
| 23abeaa61a852bc18a5be51a458114b715290e42:stub/test_perf_stub.py:generic-api-key:60 | Performance stub | Test-only idempotency key string, not an authentication credential. | 2026-12-28 |
| dbdc11799612351883691944b9b01bdb30a573f0:docs/contracts/source/s1-account.openapi.yaml:generic-api-key:70 | S1 OpenAPI example | Deliberately invalid JWT-shaped refresh-token placeholder ending in the literal word signature. | 2026-12-28 |
| dbdc11799612351883691944b9b01bdb30a573f0:docs/contracts/source/s1-account.openapi.yaml:generic-api-key:742 | S1 OpenAPI example | Deliberately invalid JWT-shaped access-token placeholder; no valid signature or credential. | 2026-12-28 |
| dbdc11799612351883691944b9b01bdb30a573f0:docs/contracts/source/s1-account.openapi.yaml:generic-api-key:743 | S1 OpenAPI example | Deliberately invalid JWT-shaped refresh-token placeholder; no valid signature or credential. | 2026-12-28 |
| 9639ff62fd5226e4cfcad7ad97a08316533d2359:openapi/S1.yaml:generic-api-key:74 | Historical S1 OpenAPI example | Truncated JWT-like access-token placeholder ending with ellipsis, not a usable token. | 2026-12-28 |
| 9351054680d7410c932cb1ec083665acba36053b:docs/resilience.md:generic-api-key:18 | Resilience documentation | Generic prose listing pending webhook auth/signature/key-rotation decisions; contains no key value. | 2026-12-28 |
| 2273d61bd0f9f3f821793eeb454d572066099c01:env.example:generic-api-key:23 | Historical env.example | Empty S3_JWT_SECRET variable placeholder; no value was committed. Current env.example removes this obsolete setting. | 2026-12-28 |
| 2273d61bd0f9f3f821793eeb454d572066099c01:src/test/java/edu/softwarelab/starter/security/JwtOwnerResolverTest.java:generic-api-key:20 | JWT owner resolver unit test | Fixed synthetic test key used only by the unit test; not used in runtime configuration. | 2026-12-28 |
| ddfec6d1cddb75719c6d30fe9822993eb4271cb9:src/test/java/edu/softwarelab/starter/api/S4RiskDecisionCallbackControllerMvcTest.java:generic-api-key:114 | S4 callback MVC test | UUIDv7 idempotency marker deliberately supplied as invalid test input, not a secret. | 2026-12-28 |
| ddfec6d1cddb75719c6d30fe9822993eb4271cb9:src/test/java/edu/softwarelab/starter/integration/s4/S4CallbackJwtVerifierTest.java:generic-api-key:19 | S4 callback verifier unit test | Fixed synthetic HMAC test key used only by unit tests; not provisioned to any environment. | 2026-12-28 |

The exception is mirrored in .gitleaksignore with an explanatory comment. Do not add real credentials to the ignore file. Any real credential found in Git history must be revoked/rotated through its owning service and must not be treated as a false positive.

## Secret scan summary (before vs after)

| Stage | Findings | Notes |
|---|---|---|
| Before Session 12 (1 Dey `main` scan) | 7 | Example OpenAPI tokens, historical empty `S3_JWT_SECRET` placeholder, and synthetic test keys. |
| Full reachable history (`--all`) | 11 | All reviewed as false positives or historical non-secret placeholders and documented below and in `.gitleaksignore`. |
| After Session 12 | 0 | Clean exit code from `gitleaks git --log-opts="--all" --redact --verbose --gitleaks-ignore-path .gitleaksignore --exit-code 1 .`. |

## Rotated secrets

No real deployed credentials were found in Git history.

- `S3_JWT_SECRET` (reported on `main` historical scan): verified via `git show 2273d61:env.example` line 23 that the committed line was an empty placeholder (`S3_JWT_SECRET=`), so no secret value was exposed and no rotation was required. The obsolete variable is removed from the current `env.example`.

## Dependency findings

| Ecosystem | Before Session 12 | After Session 12 | Key update / note |
|---|---|---|---|
| Backend (Maven / `osv-scanner` + Trivy) | Transitive `commons-compress` advisories (`GHSA-4265-ccf5-phj5`, `GHSA-4g9r-vxhx-9pgx`) | 0 HIGH/CRITICAL | Upgraded `org.apache.commons:commons-compress` to `1.28.0` in PR #142. |
| Frontend (npm / `npm audit --audit-level=high` + Trivy) | 4 CRITICAL, 3 HIGH (`vite`, `vitest`, `jsdom`, `ws`, `cross-spawn`) | 0 HIGH/CRITICAL | Remediated in CI audit/scan checks; commit regenerated lockfile directly to remove runtime lockfile mutation in CI. |

The Trivy HIGH/CRITICAL scan is newly enabled. Findings are not waived by default. For each accepted exception, record the exact vulnerability ID, affected package/version, reason it cannot currently be upgraded, compensating control, and review date here. Otherwise upgrade the dependency and retain the failing threshold.

## Shared keys with other services

| Variable name in `labbank-platform` `.env.example` | Caller | Target | What target stores |
|---|---|---|---|
| `S5_TO_S3_WEBHOOK_SECRET` | S5 | S3 | Raw HMAC-SHA256 signing secret (current key) |
| `S5_TO_S3_WEBHOOK_PREVIOUS_SECRET` (rotation only) | S5 (old key) | S3 | Previous HMAC-SHA256 key accepted only during overlap window |
| `S3_NEIGHBOR_STATUS_BEARER_TOKEN` | Neighbor service | S3 | Dedicated read-only service bearer token for status endpoint |

## Manual review items

- Verify that the deployed S5 and S3 instances receive the same current webhook secret through an approved secret channel.
- Remove the previous webhook key after the rotation overlap window.
- Keep production service-to-service traffic encrypted; local Compose PLAINTEXT is a development-only accepted risk.


## Browser security headers and CORS

The frontend Nginx server applies the shared `frontend/security-headers.conf` snippet to every response location, including the SPA, fingerprinted assets, API proxy, health/readiness proxy, robots file, and static images. It sends:

- Content Security Policy with same-origin defaults, no plugins/objects, no framing, and no external script or connection origins.
- `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, and `Referrer-Policy: strict-origin-when-cross-origin`.
- Restrictive `Permissions-Policy`, `Cross-Origin-Opener-Policy`, and `Cross-Origin-Resource-Policy`.

The application is same-origin by default: frontend Nginx proxies `/api/` to S3, so `S3_CORS_ALLOWED_ORIGINS` is empty in the checked-in `env.example`. If a separately hosted trusted browser client is required, set `S3_CORS_ALLOWED_ORIGINS` to a comma-separated list of exact `http://` or `https://` origins (including any required port, without a path). Wildcards, credentials, and arbitrary request headers are not allowed. The allowlist applies only to `/api/**`; it does not change health/readiness reachability or service-to-service authentication.

CI verifies the browser security headers on the served frontend and confirms an untrusted cross-origin preflight receives no `Access-Control-Allow-Origin` response header. Unit tests cover exact allowlist matching, default deny, wildcard rejection, and invalid origin forms.

The CSP keeps scripts and network connections same-origin; inline scripts and `eval` are not permitted. Inline styles remain allowed for compatibility with the current UI. HSTS is intentionally configured at the external TLS termination layer rather than this container, whose Nginx listener is plain HTTP; the TLS edge must set HSTS after confirming HTTPS deployment.

## Sensitive-data logging policy

Application logs must never contain customer Bearer tokens, service credentials, passwords, full account/IBAN values, national identifiers, request bodies, or raw upstream response bodies.

- Transfer creation logs only the correlation ID. Amounts and client-supplied idempotency keys are deliberately excluded.
- Upstream S1/S2/S4/S5 integration events log destination, operation/result, HTTP status where relevant, retryability, and correlation ID only; they do not log Authorization headers or payloads.
- Authentication and webhook failure handlers log fixed event descriptions, not credentials or token claims.
- The generic exception handler records only the exception type and correlation ID. It does not serialize exception messages or cause chains, which can contain data supplied by HTTP clients or upstream systems.
- Correlation IDs are operational trace identifiers, not authentication credentials. They must not be used as authorization material.

A regression test sends sentinel token, idempotency, account, IBAN, amount, and description values through transfer creation and asserts none appear in the controller's log output.
