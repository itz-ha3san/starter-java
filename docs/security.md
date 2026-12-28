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
| dc214e69d40b9b2698b9272ce43afd13c11e2556:src/test/java/edu/softwarelab/starter/security/WebhookSignatureTest.java:generic-api-key:64 | WebhookSignatureTest shared test vector | Synthetic public test-only HMAC key required for the deterministic cross-team contract test vector. It is not provisioned to any environment and grants no access. | 2026-12-28 |

The exception is mirrored in .gitleaksignore with an explanatory comment. Do not add real credentials to the ignore file. Any real credential found in Git history must be revoked/rotated through its owning service and must not be treated as a false positive.

## Dependency findings

The Trivy HIGH/CRITICAL scan is newly enabled. Findings are not waived by default. For each accepted exception, record the exact vulnerability ID, affected package/version, reason it cannot currently be upgraded, compensating control, and review date here. Otherwise upgrade the dependency and retain the failing threshold.

## Manual review items

- Verify that the deployed S5 and S3 instances receive the same current webhook secret through an approved secret channel.
- Remove the previous webhook key after the rotation overlap window.
- Keep production service-to-service traffic encrypted; local Compose PLAINTEXT is a development-only accepted risk.
