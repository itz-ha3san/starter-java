# Session 11 — S3-PAY performance evaluation (PAY-NFR-01)

## 1. NFR and controlled environment

| Parameter | Required value |
|---|---|
| Endpoint | `POST /api/v1/transfers` |
| NFR | `p95 < 800 ms` at 20 requests/second |
| Load model | k6 constant-arrival-rate; 30s warm-up, then 3m measured |
| Repetitions | 3 baseline runs and 3 runs after one evidence-based improvement |
| Historical data | 500,000 rows in `transfers`, across 1,000 account numbers |
| Neighbor stubs | S1 20ms, S4 50ms, S2 REST 30ms |
| Resource limits | app, app-2 and db each 2 CPU / 1 GiB RAM |
| Repeatability | same laptop, seed, scripts, Compose overlay and resource limits; laptop on power |

Record CPU model, RAM, operating system, Docker version and k6 version before measuring.

## 2. Important boundary of the measured request

The current S3 create endpoint returns `201 Created`. During the synchronous HTTP request it calls S1 `GET /api/v1/auth/me` and then S1 `POST /api/v1/accounts/transfer-check`. Both use the 20ms S1 stub. S4 risk assessment is dispatched from the transactional outbox after the HTTP response, so its 50ms delay is not included in the POST latency. S2 remains on Kafka by default; the 30ms S2 REST stub routes are for adapter tests and are not called synchronously by this create path.

Consequently, k6 measures response time for creating/accepting the transfer request, not completion of the full Saga through `SETTLED`. Do not label this HTTP histogram as settlement end-to-end latency. If the instructor requires time-to-settlement, instrument the lifecycle separately from initial request to authoritative final state using actual S2/S5 result contracts.

## 3. Dataset and execution

`perf/seed.sql` truncates the disposable local transfers dataset and creates exactly 500,000 deterministic, settled internal transfer rows across 1,000 source accounts. It uses the repository's actual columns (including `owner_id`) and resets statistics only when instructed; it does not use the example's obsolete `from_account_id` / `to_iban` schema. Never run this seed against shared or production databases.

Start the local-only overlay:

```bash
docker compose -f docker-compose.yml -f docker-compose.perf.yml --profile perf up -d --build app app-2 db kafka kafka-init neighbours perf-proxy prometheus grafana
docker compose -f docker-compose.yml -f docker-compose.perf.yml exec -T db psql -v ON_ERROR_STOP=1 -U "$DB_USER" "$DB_NAME" < perf/seed.sql
mkdir -p perf/data perf/results
docker compose -f docker-compose.yml -f docker-compose.perf.yml exec -T db psql -U "$DB_USER" "$DB_NAME" -At -c "SELECT DISTINCT source_account_number FROM transfers ORDER BY 1" > perf/data/ids.txt
```

Baseline:

```bash
bash perf/run.sh k6/post.js 3 -e NAME=baseline -e BASE_URL=http://perf-proxy/api/v1 -e PATH_TEMPLATE=/transfers -e BODY=data/body.json -e IDS=data/ids.txt -e RATE=20 -e P95_MS=800 -e TOKEN=s11-local-customer-token -e WARMUP=30s -e DURATION=3m
```

Each request has a new `Idempotency-Key` and a distinct source/destination account number. If baseline meets the NFR, increase load to 40 RPS then 80 RPS and continue doubling until the first failed threshold. Compare the after runs at the highest common successful offered rate.

## 4. RED metrics and dashboard

The service exposes Spring Boot Actuator Prometheus metrics at `/actuator/prometheus`. The request histogram has SLO buckets 50ms, 100ms, 200ms, 400ms, 800ms, 1s, 2s and 5s. Default Spring MVC tags include `method`, `uri` (route template) and `status`.

- Prometheus targets: `http://localhost:9090/targets` (both `app:8083` and `app-2:8083` should be UP).
- Grafana: `http://localhost:3001`.
- Dashboard: `monitoring/grafana/dashboards/red-dashboard.json` and `docs/dashboards/red-dashboard.json`.
- Screenshots must be captured locally as `docs/perf/dashboard-before.png` and `docs/perf/dashboard-after.png`; none are fabricated in this change.

## 5. Profiling and SQL evidence

During a measured load run, record a 30-second Java Flight Recording. Configure both S3 containers before starting them:

```bash
JAVA_TOOL_OPTIONS=-XX:StartFlightRecording=delay=40s,duration=30s,filename=/tmp/s3-session11.jfr,settings=profile
```

Copy the JFR files out of both containers and create Flame Graphs in JDK Mission Control. Store them as `docs/perf/profile-before.svg` and `docs/perf/profile-after.svg`.

Enable `pg_stat_statements` through the local Postgres Compose command. After each test, capture the five statements with highest `total_exec_time`:

```sql
SELECT calls, round(total_exec_time::numeric, 2) AS total_ms,
       round(mean_exec_time::numeric, 3) AS mean_ms,
       left(regexp_replace(query, '\\s+', ' ', 'g'), 180) AS query
FROM pg_stat_statements
ORDER BY total_exec_time DESC
LIMIT 5;
```

Select the actual SQL observed for the hot path and run `EXPLAIN (ANALYZE, BUFFERS)` three times. Save raw outputs and explain which plan operation dominates. Do not select or report an EXPLAIN query by guess.

## 6. Hypothesis and one improvement

After the baseline, write and commit a data-backed hypothesis as a separate commit. Then choose exactly one change based on JFR, SQL, connection-pool or wait evidence. Current code inspection shows that the S1 Transfer-check is called inside the `TransferService.createTransfer` transaction; this is only a candidate, not a proven bottleneck. Do not move the network call across the transaction boundary, add an index, change pools or parallelize calls until the profile/SQL evidence supports that choice.

No financial decisions, transfer states, quotas or S4 risk assessments are cached. Account-status caching is permitted only as a short TTL with agreed `AccountStatusChanged` invalidation; no such cache is introduced here.

After a single change, repeat exactly the same seed, machine limits, script, 30s warm-up and 3m measurement three times. Record medians for p50, p95, p99, throughput, error rate and dropped iterations. Keep all raw JSON files under `perf/results/`.

## 7. CI smoke and frontend

The `perf-smoke` CI job uses 10,000 rows, 5 RPS for 30 seconds, and a loose p95 guard of 2,400ms (3x the NFR). It detects gross regressions on shared GitHub runners; it is not acceptance evidence for the 20 RPS NFR.

The existing React transfer-history view already sends `cursor`, consumes `next_cursor`, and renders a “show more” button. Preserve it; do not replace the real `data` page DTO with the generic sample `items` DTO. Record the gzipped primary bundle size, Lighthouse Mobile Performance and DevTools Network Waterfall before/after locally.

## 8. Results (must be filled from real runs)

| Metric | Baseline run 1 | Run 2 | Run 3 | Median | After run 1 | Run 2 | Run 3 | Median |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| p50 (ms) | pending | pending | pending | pending | pending | pending | pending | pending |
| p95 (ms) | pending | pending | pending | pending | pending | pending | pending | pending |
| p99 (ms) | pending | pending | pending | pending | pending | pending | pending | pending |
| Throughput (req/s) | pending | pending | pending | pending | pending | pending | pending | pending |
| Error rate | pending | pending | pending | pending | pending | pending | pending | pending |
| dropped_iterations | pending | pending | pending | pending | pending | pending | pending | pending |

**Acceptance is not confirmed until the measured p95 is below 800ms at 20 RPS with the required error/drop limits and the before/after evidence exists.** All pending values are deliberate; do not fill them with estimates.
