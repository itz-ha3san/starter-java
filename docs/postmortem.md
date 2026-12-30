# Postmortem: Incoming X-Correlation-ID Was Replaced

- **Date and authors:** 2026-12-30 — Erfan Rajabi
- **Related feedback:** Session 13 handout, Section 1 — S3, second feedback item: Preserve the incoming `X-Correlation-ID` even when it is not a UUID.
- **Fix:** https://github.com/itz-ha3san/starter-java/pull/154

## What happened and its impact

The S3 `CorrelationIdFilter` replaced incoming non-UUID `X-Correlation-ID` values with newly generated UUIDs. This broke correlation with upstream services because the identifier received by S3 no longer matched the identifier used by the caller. As a result, logs across services could not reliably be correlated for the same request.

## Root cause

The filter treated UUID format validation as a requirement for correlation IDs. It trimmed incoming values, attempted to parse them as UUIDs, and generated a replacement when parsing failed. The implementation therefore mixed identifier propagation with format validation.

## Why it was not detected earlier

Existing tests covered valid UUIDs and missing headers, but did not cover preservation of a non-UUID incoming value. The regression test `preservesIncomingNonUuidCorrelationId` exposed the issue: before the fix, 1 of 3 filter tests failed because the received value was replaced. The controller-level malformed-ID validation test covered a separate responsibility and was intentionally left unchanged.

## Actions

| # | Action | Type | Owner | Jira Issue |
|---|---|---|---|---|
| 1 | Extend filter tests to cover blank/missing headers, exact incoming-value preservation, response propagation, and MDC cleanup on exceptions. | Prevention | Erfan Rajabi | [KAN-115](https://labse1.atlassian.net/browse/KAN-115) |
| 2 | Add OpenTelemetry and Jaeger tracing, and verify matching trace and log identifiers for a real request. | Detection | Erfan Rajabi | [KAN-116](https://labse1.atlassian.net/browse/KAN-116) |
| 3 | Ensure correlation regression tests run in CI and document a Compose smoke check for trace/log correlation. | Prevention | Erfan Rajabi | [KAN-117](https://labse1.atlassian.net/browse/KAN-117) |