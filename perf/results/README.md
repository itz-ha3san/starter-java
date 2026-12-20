# k6 result files

The local runner writes one JSON file per run here. Keep the three baseline runs and three after runs, and do not overwrite raw results. CI smoke JSON is uploaded as a workflow artifact and is not the 20 RPS NFR measurement. Only populate the report with values extracted from these files.
