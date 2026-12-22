# Evidence from local performance runs

This directory stores actual local test evidence. Do not commit generated or synthetic screenshots as if they were measured.

The local neighbour stub implements HTTP/1.1 request framing for both `Content-Length` and `Transfer-Encoding: chunked`; it closes each response connection to avoid request-body desynchronization. `python3 -m unittest discover -s stub -p 'test_*.py' -v` includes a chunked S4 Risk assessment regression test. The CI smoke also asserts that the async outbox drains and the final stub counters contain no unmatched paths or invalid request bodies.

## Reproducible before/after runs

The guarded helper runs the full local two-replica Compose stack, seeds exactly 500,000 transfers across 1,000 account numbers before each run, validates the seed, executes three 20 RPS / 30s warm-up / 3m measured k6 runs by default, captures a JFR profile from both replicas, and gathers PostgreSQL diagnostics:

```bash
CONFIRM_DISPOSABLE_DB=YES bash perf/run-measurement.sh baseline
```

For Windows PowerShell (with Bash or Git Bash available), set the confirmation variable in the current terminal:

```powershell
$env:CONFIRM_DISPOSABLE_DB = "YES"
bash perf/run-measurement.sh baseline
```

The runner accepts `RUNS` to execute one run for the capacity sweep; the default remains three:

```bash
RATE=40 RUNS=1 CAPTURE_JFR=0 CONFIRM_DISPOSABLE_DB=YES bash perf/run-measurement.sh capacity-40
```

After a single evidence-based optimization has been reviewed and merged into the local working tree, run the identical three-run command with `after`:

```bash
CONFIRM_DISPOSABLE_DB=YES bash perf/run-measurement.sh after
```

This helper runs `TRUNCATE TABLE transfers CASCADE` via the seed scripts. Use only a disposable local Compose database; never point it at staging or production. The helper starts missing services and reuses healthy running containers; it does not force-recreate PostgreSQL, Kafka, Prometheus, Grafana or the neighbour stub between runs. Compose only recreates containers when their image/configuration changes. The performance Compose overlay adds `kafka-init` as a `service_completed_successfully` prerequisite for both app replicas. The runner does not select it explicitly: Compose must start and complete topic initialization before either replica. `kafka-init` now also repairs pre-existing topics that were auto-created with fewer than three partitions (`--alter --partitions 3`), and the Kafka broker sets `KAFKA_NUM_PARTITIONS=3` so accidental auto-creation cannot produce a 1-partition topic. Readiness verifies that all 11 required S3 topics exist with exactly three partitions before k6 starts. A replica newly recreated by Compose already has fresh JFR state; a replica Compose reuses is restarted once to discard any stale/unfinished recording and begin a fresh profile. Readiness checks use bounded HTTP timeouts, validate both replicas' DB/Kafka dependency status, require the `s3-payment-service` Kafka consumer group to be `Stable` with at least four members, exercise the proxy and neighbour-stub routes, require exactly two healthy Prometheus targets and verify Grafana's database.

Default JFR duration is 15 minutes. The actual Baseline recording was verified to include all three complete 180-second measured k6 windows on both replicas (the exact UTC windows are in `jfr-summary-baseline.json`). For an unusually slow startup or longer run sequence, override `JFR_DURATION=20m` and set `JFR_WAIT_TIMEOUT_SECONDS=1260`. Use `CAPTURE_JFR=0` for capacity sweeps so the profiling overhead does not vary between short load points. The `TOKEN`, `RATE`, `RUNS`, `P95_MS`, `WARMUP`, `DURATION`, `JFR_DELAY`, and `JFR_DURATION` values can also be overridden.

## Generated evidence

- `perf/results/<name>-<timestamp>.json`: one immutable k6 result per run; preserve all three baseline and three after files.
- `profile-<name>-app-1.jfr` and `profile-<name>-app-2.jfr`: raw Java Flight Recorder data for both replicas.
- `pg-stat-statements-<name>.txt`: top five statements by cumulative execution time from the final repetition. The runner resets PostgreSQL statement counters **after** seed validation and immediately before k6, so validation/preflight SQL is excluded.
- `explain-<name>.txt`: three `EXPLAIN (ANALYZE, BUFFERS)` executions of the current idempotency lookup candidate. If the measured top-five list identifies a different hot query, replace this query with the actual one and document the reason.
- `pg-activity-<name>.txt` and `index-usage-<name>.txt`: database waits and index usage after the run. The activity snapshot is post-load; do not use it to claim no peak contention.
- `neighbour-stats-<name>.json`: call counts for the S1/S4/S2 neighbour stub after all asynchronous outbox messages have drained.
- `baseline-k6.json` and `jfr-summary-baseline.json`: checked-in summaries of the actual baseline measurement and JFR analysis.

The accompanying CPU execution-sample SVG exports are supplied separately with the report delivery; they are sampled CPU flame graphs, not wall-clock/off-CPU profiles. Inspect the raw recordings in JDK Mission Control for Wall-clock, Thread States and Socket I/O before selecting a concurrency optimization.

## Grafana interpretation

The dashboard separates the instantaneous request rate over the last minute from the peak request rate during the selected range. A current value of zero after k6 finishes is expected; use the peak panel and historical time series to inspect the test window. The `/actuator/**` paths are excluded from application traffic panels so Prometheus scrapes do not distort the business endpoint rate. Histogram p95 is interpolated from configured buckets and is an estimate; use raw k6 p95 for `PAY-NFR-01`.

## Benchmark scope

The measured k6 p95 is the HTTP `201 Created` transfer-acceptance response. The S4 risk assessment and the rest of the Saga continue asynchronously through the outbox; do not report the POST p95 as end-to-end time-to-`SETTLED`. CI Performance Smoke is a short 5 RPS / 30s regression sentinel with a smaller data set, not the 20 RPS / 500k local acceptance benchmark.

If seed execution, account-ID generation, PostgreSQL statistics reset, or seed validation fails before the first k6 iteration, `perf/run.sh` exits with status `20`. The top-level measurement helper skips JFR polling because no measured workload started. A nonzero k6/load result after a workload has started still preserves JFR and diagnostic collection.
