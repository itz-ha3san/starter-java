# S3 Security Threat Model

Last reviewed: 2026-12-28  
Scope: S3 Payment Orchestration Service, including the S5 settlement webhook and the neighbor-facing status endpoint.

## 1. System and data-flow overview

### Assets

- Customer access tokens issued by S1.
- Transfer records, account identifiers, amounts, statuses, and settlement references.
- S5 webhook signing secrets (current and previous rotation key).
- Internal service credentials, including the neighbor-status bearer token.
- Transfer events, idempotency records, and outbox messages.
- Correlation identifiers and operational logs.

### Actors and trust boundaries

- **Customer / Frontend** — untrusted client; sends customer access token and transfer request to S3.
- **S3 API** — trusted application boundary; validates request data and coordinates the payment saga.
- **S1 Account** — identity and account-ownership authority; validates the customer token and returns canonical user/account identity.
- **S2 Ledger** — internal ledger service reached through Kafka by default; REST transport is gated behind the accepted-contract configuration.
- **S4 Risk** — external risk dependency; callback authentication uses its dedicated JWT/JWKS trust boundary.
- **S5 Settlement** — external settlement service; sends signed settlement webhooks to S3.
- **Neighbor service** — authorized service consumer of the read-only transfer-status endpoint.
- **PostgreSQL / Kafka** — S3 persistence and asynchronous messaging stores.

### Data flow (logical)

    Customer / Frontend
      | Authorization: Bearer <S1 customer token>
      | POST /api/v1/transfers (validated JSON)
      v
    [S3 REST API] ---- GET /auth/me + transfer-check ----> [S1]
      |                    canonical user_id + owner_id binding
      |
      +---- transactional transfer + outbox -----------> [PostgreSQL]
      |
      +---- risk assessment / authenticated callback --> [S4]
      |
      +---- Kafka commands and results -----------------> [S2 Ledger]
      |
      +<--- Kafka settlement events -------------------- [S5]
      |
      +<--- POST /api/v1/webhooks/s5/settlement ---------- [S5]
      |       X-LabBank-Signature: t=...,v1=...
      |       HMAC-SHA256 over timestamp + raw body
      |
      +<--- GET /api/v1/transfers/{id}/status ------------ [Neighbor]
              dedicated service bearer token

Trust boundaries exist at every HTTP/Kafka service boundary and between the public client and S3. PostgreSQL and Kafka are infrastructure dependencies and must not be exposed as public client interfaces.

## 2. STRIDE threat register

| ID | STRIDE category / threat | Mitigation and implementation | Attack test / current coverage |
|---|---|---|---|
| S1 | **Spoofing — forged or expired customer identity.** An attacker submits a missing, malformed, or invalid customer token to create or read transfers. | S3 accepts only a Bearer token, bounds its length, and delegates signature/expiry/account-status validation to S1. The canonical user UUID comes from S1 /auth/me; the raw token is request-scoped and is not persisted or logged. Code: src/main/java/edu/softwarelab/starter/security/S1CustomerIdentityResolver.java; src/main/java/edu/softwarelab/starter/api/TransferController.java; src/main/java/edu/softwarelab/starter/integration/s1/S1AccountClient.java. | TransferControllerMvcTest.createTransferRejectsMissingCustomerBearerToken; TransferControllerMvcTest.createTransferRejectsCustomerTokenRejectedByS1. |
| T1 | **Tampering — forged or modified S5 settlement webhook.** An attacker changes settlement outcome/body or submits a fabricated callback. | Verify HMAC-SHA256 over the exact raw request bytes and the timestamp prefix before JSON parsing. Require the documented header format, bind X-LabBank-Event-Id to envelope.message_id and X-Correlation-ID to envelope.correlation_id, enforce a ±5 minute window, compare digests in constant time, and accept current/previous keys only for rotation. Code: src/main/java/edu/softwarelab/starter/security/WebhookSignature.java; src/main/java/edu/softwarelab/starter/security/S5WebhookSignatureVerifier.java; src/main/java/edu/softwarelab/starter/api/S5SettlementWebhookController.java. | S5SettlementWebhookControllerTest.rejectsMissingOrInvalidSignatureBeforeProcessingEvent; S5SettlementWebhookControllerTest.rejectsTamperedRawBodyBeforeJsonProcessing; WebhookSignatureTest.rejectsWrongKey; WebhookSignatureTest.sharedTestVectorMatchesContract. |
| R1 | **Repudiation / replay — duplicate or stale settlement delivery.** A sender or intermediary retries a previously delivered event or replays an old signed request. | The signature timestamp is checked against the five-minute tolerance. The controller passes the event ID to the settlement-result service, which is responsible for durable idempotency; duplicate deliveries return a duplicate outcome rather than applying a second business effect. Code: src/main/java/edu/softwarelab/starter/api/S5SettlementWebhookController.java; src/main/java/edu/softwarelab/starter/service/S5SettlementResultService.java. | S5SettlementWebhookControllerTest.rejectsExpiredSignature; S5SettlementWebhookControllerTest.returns200ForDuplicateDeliveryWithoutSecondBusinessEffect. |
| I1 | **Information disclosure — BOLA / cross-customer transfer lookup.** A customer guesses another customer's transfer UUID and attempts to read its details, history, or events. | The authenticated owner UUID is supplied by S1, not by the request. Detail lookup uses findByIdAndOwnerId; history queries include owner_id before pagination. A missing or non-owned transfer is intentionally represented as 404, avoiding disclosure that another customer's transfer exists. Code: src/main/java/edu/softwarelab/starter/api/TransferController.java; src/main/java/edu/softwarelab/starter/service/TransferService.java; src/main/java/edu/softwarelab/starter/domain/TransferRepository.java. | CustomerTransferStatusControllerMvcTest.anotherOwnersTransferIsIndistinguishableFromMissingTransfer; CustomerTransferStatusControllerMvcTest.missingTransferReturnsSameNotFoundContractAsCrossOwnerTransfer; TransferPostgresIntegrationTest.historyIsOwnerScopedAndUsesStableKeysetPagination (also asserts detail lookup rejects a different owner). |
| E1 | **Elevation of privilege — unauthorized neighbor access / client-controlled ownership.** A caller attempts to access the neighbor status API without the dedicated service identity, or attempts to choose a different owner through request JSON. | The neighbor endpoint validates its dedicated bearer credential before database access. Transfer creation derives owner identity from S1; the request DTO exposes no owner_id, status, or balance field and only maps approved request properties. Code: src/main/java/edu/softwarelab/starter/security/ServiceTokenValidator.java; src/main/java/edu/softwarelab/starter/api/NeighborTransferStatusController.java; src/main/java/edu/softwarelab/starter/api/TransferController.java. | NeighborTransferStatusControllerMvcTest.getTransferStatusRejectsMissingServiceTokenBeforeDatabaseAccess; TransferControllerMvcTest.createTransferUsesOneCustomerTokenForS3AndS1; TransferControllerMvcTest.createTransferIgnoresClientSuppliedOwnerStatusAndBalanceFields. |
| D1 | **Denial of service — oversized request bodies.** An unauthenticated caller submits a very large or chunked body to consume memory or tie up request processing. | A highest-precedence servlet filter enforces a configurable 1 MiB maximum for fixed-length and chunked requests, returns generic 413 Problem Details, and does not invoke MVC/business handlers. Code: src/main/java/edu/softwarelab/starter/security/RequestBodySizeLimitFilter.java. | RequestBodySizeLimitFilterTest.oversizedBodyReturns413ProblemAndNeverInvokesDownstreamChain. |
| D1 | **Denial of service — oversized request bodies.** An unauthenticated caller submits a very large or chunked body to consume memory or tie up request processing. | A highest-precedence servlet filter enforces a configurable 1 MiB maximum for fixed-length and chunked requests, returns generic 413 Problem Details, and does not invoke MVC/business handlers. Code: src/main/java/edu/softwarelab/starter/security/RequestBodySizeLimitFilter.java. | RequestBodySizeLimitFilterTest.oversizedBodyReturns413ProblemAndNeverInvokesDownstreamChain. |
| T2 | **Tampering — malformed financial input.** An attacker supplies zero, negative, decimal, non-integer, or out-of-range amount values, or inconsistent source/destination fields. | DTO validation requires a positive integer amount within signed 64-bit range, validates account/IBAN shapes and destination combinations, and converts with longValueExact(). Service validation repeats business invariants. Code: src/main/java/edu/softwarelab/starter/api/TransferController.java; src/main/java/edu/softwarelab/starter/service/TransferService.java. | TransferControllerMvcTest.createTransferRejectsEveryBoundaryAndCrossFieldViolationBeforeCallingService. |

## 3. Authorization policy: 403 vs 404

For customer-owned transfer resources, S3 uses **404 Not Found** when the transfer does not exist or is not owned by the authenticated customer. This prevents a caller from distinguishing another customer's transfer UUID from a nonexistent UUID. A validly authenticated customer who is disallowed from performing an operation for a business-rule reason receives 403 where the contract explicitly represents a forbidden action.

Authentication failures use 401. Missing server-side credentials/configuration fail closed with 503 rather than silently disabling authentication.

## 4. Token and service-to-service policy

- **Customer token:** S1 is the sole authority for the S1-issued customer token. S3 forwards it to S1 for /auth/me and account transfer-check; S3 does not decode, re-sign, persist, or log it.
- **S1 ownership binding:** the user UUID from /auth/me must match source.owner_id returned by S1 transfer-check before a transfer is created.
- **S5 webhook:** HMAC-SHA256 uses the exact raw body bytes and t + "." + body. The current key is mandatory; the previous key is optional and intended only for controlled rotation.
- **Neighbor status:** uses a dedicated read-only service bearer token, separate from customer credentials and webhook signing keys.
- **S4 callback:** uses a dedicated JWT/JWKS trust configuration, separate from customer and neighbor credentials.
- **S2:** Kafka is the default transport. The REST transport remains disabled until the complete provider contract and joint acceptance are in place.

## 5. Accepted risks and known gaps

1. **Plaintext inside local Compose:** the local Compose Kafka listeners use PLAINTEXT and the sample stack is a development topology. Do not treat this as a production network design; production service traffic must use the deployment platform's private networking and transport encryption.
2. **Request body size:** the application enforces a configurable 1 MiB cap before MVC processing and returns 413 without invoking downstream handlers; this is covered by RequestBodySizeLimitFilterTest.
3. **BOLA coverage:** customer status has an explicit cross-owner-vs-missing 404 test, and PostgreSQL integration tests verify owner-scoped history and detail lookup. Keep these tests in the required CI suite.
4. **Mass assignment:** the request DTO excludes protected state fields and the MVC attack test verifies that client-supplied owner_id, status, and balance values do not reach the service.
5. **Rate limiting:** no application-level rate-limiting control was verified in this repository. Apply rate limits at the edge/API gateway according to deployment requirements.
6. **Key provisioning:** HMAC keys must be generated and exchanged through an approved secret manager or secure out-of-band channel. Never place real keys in Git, Jira, logs, or chat.

## 6. Verification commands

Run the focused security tests:

    mvn -Dtest=TransferControllerMvcTest,NeighborTransferStatusControllerMvcTest,S5SettlementWebhookControllerTest,WebhookSignatureTest test

Run the complete backend suite:

    mvn test

The threat model is not a substitute for the Exercise 12 CI attack-test, secret-scanning, dependency-scanning, and deployment checks. Known gaps above must remain visible until their tests or controls are implemented.
