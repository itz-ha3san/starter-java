# S4 REST outbox dispatch: bottleneck analysis and bounded concurrency

## Evidence from the pre-change capacity runs

The Session 11 local Compose measurements used two S3 application replicas and an S4 neighbour stub with a fixed 50 ms delay for each risk-assessment POST.

- At 40 offered requests/s, the synchronous endpoint sustained 40 requests/s with p95 62 ms and 0% errors. The outbox had 3,254 pending/processing rows when drain-wait began and drained in about 104 seconds.
- At 80 offered requests/s, the synchronous endpoint sustained 80 requests/s with p95 61.2 ms and 0% errors. The outbox had 11,533 pending/processing rows when drain-wait began; after the harness's 180-second drain deadline, 6,376 PENDING and 14 PROCESSING rows remained.
- The outbox drain rate in the 80 RPS run was about 5,143 / 180 = 28.6 messages/s.

The HTTP acceptance NFR therefore passed, but the asynchronous S4 handoff did not keep up with the incoming work at 80 RPS.

## Root cause in the previous dispatcher

Before this change, one `@Scheduled` invocation claimed up to 25 rows and processed them in a serial loop. The S4 risk-assessment call is a synchronous `RestClient` request, and the local S4 stub deliberately waits 50 ms before responding. The same scheduler used a 500 ms fixed delay after the entire batch completed.

For a full batch, the idealized per-replica rate was:

```text
25 / (25 * 0.050 s + 0.500 s) = 14.29 messages/s
2 replicas * 14.29 = 28.57 messages/s
```

This matches the measured 28.6 messages/s. The bottleneck was the serial S4 REST delivery loop plus the batch-level polling delay, not the synchronous transfer endpoint or the PostgreSQL transfer insert.

## Change in this PR

- S4 REST rows are claimed by a dedicated S4 poller; the Kafka dispatcher explicitly excludes the S4 REST topic and remains serial.
- A bounded worker pool processes independent S4 risk assessments concurrently.
- A semaphore reserves a worker slot before the repository claims a row. The poller claims no more S4 rows than currently available worker permits, so there is no growing local queue of leased rows.
- The S4 poll interval defaults to 50 ms and worker concurrency defaults to 8 per application instance. The worker concurrency can be configured from 1 to 16.
- S4 request authentication/token rotation remains safe for concurrent calls because token acquisition and refresh are synchronized in the existing S4 client.
- `TransferService` creates one deterministic S4 outbox UUID per transfer (`nameUUIDFromBytes`); duplicate enqueue attempts therefore converge on the same row. The parallel workers process independent transfer assessments.
- The existing 30-second PostgreSQL lease, `SKIP LOCKED`, first-attempt timestamp, retry/backoff policy, and stable outbox UUID Idempotency-Key are retained.
- The existing S4 client serializes service-token acquisition and refresh, so concurrent assessments share the cached service token without racing refresh-token rotation.
- On shutdown, the S4 executor is given a graceful completion window; unfinished rows remain recoverable through the existing expired-lease path.

## Configuration

- `S3_OUTBOX_S4_WORKER_CONCURRENCY` (default `8`, valid range `1..16` per S3 instance)
- `S3_OUTBOX_S4_POLL_INTERVAL_MS` (default `50`)

Concurrency is per process. Two replicas at the default setting can have at most 16 S4 assessments in flight. These settings are controls, not a production-capacity guarantee; they must be matched to the actual S4 service's limits and latency.

## Validation still required after merge

Re-run the same deterministic workload with the same two replicas, 500,000 transfer seed rows, 1,000 account numbers, 30-second warmup and 180-second measured interval. Verify both dimensions:

1. HTTP: offered and achieved RPS, p95/p99, errors and dropped iterations.
2. Async: outbox backlog at the end of offered load, drain rate/time, retry counts and any PROCESSING lease expirations.

Do not declare 80 RPS sustainable based on the HTTP result alone. Compare post-change results with the pre-change runs above and repeat the highest passing load point three times before reporting it as validated sustained capacity.
