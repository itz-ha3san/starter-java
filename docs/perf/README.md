# Evidence from local performance runs

This directory stores actual local test evidence. Do not commit generated or synthetic screenshots as if they were measured.

The local neighbour stub implements HTTP/1.1 request framing for both `Content-Length` and `Transfer-Encoding: chunked`; it closes each response connection to avoid request-body desynchronization. `python3 -m unittest discover -s stub -p 'test_*.py' -v` includes a chunked S4 Risk assessment regression test. The CI smoke also asserts that the async outbox drains and the final stub counters contain no unmatched paths or invalid request bodies.

## Reproducible before/after runs

The guarded helper runs the full local two-replica Compose stack, seeds exactly 500,000 transfers across 1,000 account numbers before each run, validates the seed, executes three 20 RPS / 30s warm-up / 3m measured k6 runs, captures a 15-minute JFR profile from both replicas, covering the three repeated runs, and gathers PostgreSQL diagnostics:

```bash
CONFIRM_DISPOSABLE_DB=YES bash perf/run-measurement.sh baseline
```

For Windows PowerShell (with Bash or Git Bash available), set the confirmation variable in the current terminal:

```powershell
$env:CONFIRM_DISPOSABLE_DB = "YES"
bash perf/run-measurement.sh baseline
```

After a single evidence-based optimization has been reviewed and merged into the local working tree, run the identical command with `after`:

```bash
CONFIRM_DISPOSABLE_DB=YES bash perf/run-measurement.sh after
```

Or from the same PowerShell session:

```powershell
bash perf/run-measurement.sh after
Remove-Item Env:CONFIRM_DISPOSABLE_DB
```

This helper runs `TRUNCATE TABLE transfers CASCADE` via the seed scripts. Use only a disposable local Compose database; never point it at staging or production. It recreates the local performance stack. The `TOKEN`, `RATE`, `P95_MS`, `WARMUP`, `DURATION`, `JFR_DELAY`, and `JFR_DURATION` values can be overridden through environment variables. The default S3 customer token is a local stub token; use the actual test token only if your local S1 setup requires one.

## Generated evidence

- `perf/results/<name>-<timestamp>.json`: one immutable k6 result per run; preserve all three baseline and three after files.
- `profile-<name>-app-1.jfr` and `profile-<name>-app-2.jfr`: raw 15-minute Java Flight Recorder profile data for each replica. Open these in JDK Mission Control, inspect Wall-clock/Socket I/O and Thread states, and export a Flame Graph as `profile-before.svg` / `profile-after.svg`.
- `pg-stat-statements-<name>.txt`: top five statements by cumulative execution time from the third run (the runner resets stats before every independent run).
- `explain-<name>.txt`: three `EXPLAIN (ANALYZE, BUFFERS)` executions of the current idempotency lookup candidate. If the measured top-five list identifies a different hot query, replace this query with the actual one and document the reason.
- `pg-activity-<name>.txt` and `index-usage-<name>.txt`: database waits and index usage after the run.
- `neighbour-stats-<name>.json`: call counts for the S1/S4/S2 neighbour stub after all asynchronous outbox messages have drained. This documents which provider routes were actually exercised by the selected transport.

The CI Docker Build Check also stores a current Lighthouse Mobile HTML/JSON report and a machine-readable request-waterfall extract as the `s3-frontend-lighthouse-mobile` artifact. That CI snapshot is useful for detecting regressions but is not the local before/after comparison. Save real Grafana screenshots during the measured load as `dashboard-before.png` and `dashboard-after.png`; save local DevTools Network Waterfall screenshots separately if the instructor requires images. The scripts cannot fabricate browser evidence.

The measured k6 p95 is the HTTP `201 Created` transfer-acceptance response. The S4 risk assessment and the rest of the Saga continue asynchronously through the outbox; do not report the POST p95 as end-to-end time-to-`SETTLED`.
