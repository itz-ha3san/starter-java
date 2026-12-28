# Security attack-test suite

This suite is a required, standalone CI job on every pull request targeting `main` and every push to `main`. The normal backend `mvn verify` suite also runs these tests; the dedicated job makes the security gate visible and independently required.

## Required attack coverage

| Threat class | Test(s) | Expected security property |
|---|---|---|
| BOLA / cross-owner access | `CustomerTransferStatusControllerMvcTest.anotherOwnersTransferIsIndistinguishableFromMissingTransfer`; `missingTransferReturnsSameNotFoundContractAsCrossOwnerTransfer` | A transfer owned by another customer is indistinguishable from a missing transfer (404). |
| Invalid customer identity | `TransferControllerMvcTest.createTransferRejectsMissingCustomerBearerToken`; `createTransferRejectsCustomerTokenRejectedByS1` | Missing/rejected credentials return 401 and the transfer service is never called. |
| Mass assignment / privilege escalation | `TransferControllerMvcTest.createTransferIgnoresClientSuppliedOwnerStatusAndBalanceFields` | Client-supplied owner/status/balance do not override server-derived identity or state. |
| Request-size denial of service | `RequestBodySizeLimitFilterTest.oversizedBodyReturns413ProblemAndNeverInvokesDownstreamChain` | Oversized fixed-length or chunked bodies receive 413 and never reach downstream MVC/business handlers. |
| Invalid input | `TransferControllerMvcTest.createTransferRejectsEveryBoundaryAndCrossFieldViolationBeforeCallingService` | Invalid amounts and cross-field combinations are rejected before business service execution. |
| Service-to-service authentication | `NeighborTransferStatusControllerMvcTest.getTransferStatusRejectsMissingServiceTokenBeforeDatabaseAccess`; `ServiceTokenValidatorTest` | Missing or malformed service credentials fail closed before repository access. |
| S5 team-specific webhook attacks | `S5SettlementWebhookControllerTest.rejectsMissingOrInvalidSignatureBeforeProcessingEvent`; `rejectsTamperedRawBodyBeforeJsonProcessing`; `rejectsExpiredSignature`; `WebhookSignatureTest.rejectsWrongKey`; `rejectsOldAndFutureTimestamps` | Missing, forged, tampered, and stale signatures are rejected; the event-result service is not called. |
| Replay / duplicate delivery | `S5SettlementWebhookControllerTest.returns200ForDuplicateDeliveryWithoutSecondBusinessEffect` | Duplicate event delivery does not cause a second business effect. |

The tests use disposable test credentials and keys defined in test code; no production credential or environment secret is required.

## Local command

```bash
mvn -s .mvn-settings.xml -B -ntp \
  -Dtest=CustomerTransferStatusControllerMvcTest,TransferControllerMvcTest,NeighborTransferStatusControllerMvcTest,S5SettlementWebhookControllerTest,WebhookSignatureTest,ServiceTokenValidatorTest \
  test
```

## Mutation sanity

The negative-path assertions are designed to fail if their corresponding guard is removed: authentication tests verify no service/repository interaction, webhook tests verify no event processing, and BOLA tests assert the owner-scoped 404 contract. A formal mutation-testing engine (for example PIT) is not configured in this repository yet; do not report mutation testing as an automated CI gate until it is added and run.
