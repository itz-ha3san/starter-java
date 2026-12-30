
# S3 Local Tracing and Log Correlation

## Purpose

This guide describes how to run the S3 Payment Service with Jaeger
and verify that an incoming correlation ID can be associated with
the corresponding OpenTelemetry trace and application log.

## Prerequisites

- Docker and Docker Compose
- The S3 repository cloned locally
- The application's required environment variables configured

## 1. Start the services

From the repository root, run:

```powershell
docker compose up -d --build
```

Check that the application and Jaeger are running:

```powershell
docker compose ps app app-2 jaeger
```

The Jaeger UI is available at:

http://localhost:16686

The S3 application is available at:

http://localhost:8083

## 2. Verify application health

Send a health request:

```powershell
curl.exe -i http://localhost:8083/health
```

Expected result:

- HTTP 200 OK
- Response body: `{"status":"ok"}`

## 3. Verify trace/log correlation

Send a request with a non-UUID correlation ID:

```powershell
curl.exe -i `
  -H "X-Correlation-ID: check-3" `
  http://localhost:8083/api/v1/health
```

**Important:** `/api/v1/health` is intentionally a non-existent route.
The resulting HTTP 500 is expected for this diagnostic check.
It triggers application exception logging and is not a health-check
or business-functionality test.

The response should preserve the incoming value in its
`X-Correlation-ID` header.

Find the corresponding application log:

```powershell
docker compose logs --since=3m --no-color app |
  Select-String "check-3"
```

Inspect the JSON log entry and record:

- `correlation_id`: should equal `check-3`
- `trace_id`: should be non-empty

For example, the verified trace ID from the Session 13 run was:

`ed3f8e18850d934db6a9074e6ee92593`

## 4. Find the matching trace in Jaeger

1. Open http://localhost:16686.
2. Select `s3-payment-service` as the service.
3. Search for the `trace_id` extracted from the application log.
4. Open the matching trace.

The trace ID shown in Jaeger must exactly match the `trace_id`
in the application log.

## 5. Acceptance criteria

The local smoke check passes when:

- The application is running and `/health` returns HTTP 200.
- The diagnostic request preserves the supplied correlation ID.
- The corresponding application log contains both a non-empty
  `trace_id` and the supplied `correlation_id`.
- Jaeger contains a trace whose ID matches the log's `trace_id`.

The diagnostic route intentionally returns HTTP 500 because it does
not exist. This does not indicate a tracing failure.

## 6. CI regression tests

The Backend CI job runs:

```bash
mvn -s .mvn-settings.xml -B -ntp verify
```

This executes the backend regression test suite, including the
`CorrelationIdFilter` tests. A successful Backend CI job is required
before merging changes.
