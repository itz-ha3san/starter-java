# Evidence from local performance runs

This directory stores actual local test evidence. Do not commit generated or synthetic screenshots as if they were measured.

Required evidence:
- `dashboard-before.png` and `profile-before.svg` after the 3 baseline runs.
- `dashboard-after.png` and `profile-after.svg` after one evidence-based optimization and 3 comparable after runs.
- Raw `EXPLAIN (ANALYZE, BUFFERS)` output for the real hot query (three repetitions) and the top five `pg_stat_statements` results.
- Frontend DevTools Network Waterfall screenshots before/after if an unnecessary chained request is identified.

The setup PR contains placeholders only. All evidence must come from the team's measured local Compose environment.
