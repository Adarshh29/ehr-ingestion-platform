# Reproducible performance experiments

Start the Compose environment, then run from the repository root:

```bash
python load/benchmark.py --jobs 200 --concurrency 8 --warmup 10 --output load/results/baseline.json
python load/benchmark.py --jobs 1000 --concurrency 32 --warmup 10 --output load/results/concurrency-32.json
python load/benchmark.py --jobs 1000 --concurrency 32 --format HL7_V2 --output load/results/hl7.json
```

The generator uses only synthetic patients. Each virtual user submits a unique job and polls it to completion before moving to the next job. This is a **closed-loop workload**. It does not establish maximum capacity under an unbounded arrival rate. Compare runs with the same payload format, patient count, polling interval, warmup, resource limits and hardware. Run several repetitions; retain every report, including failures. Start with a small run and increase concurrency deliberately.

To isolate durable HTTP submission, use `--mode submission`. This mode only requires the intake service and its PostgreSQL database, stops timing at HTTP 202, and reports `completionMeasured: false`. It does not poll or claim worker throughput or completed ingestion. Outbox publishing may be disabled for an explicit intake-only experiment; the accepted jobs remain queued until a publisher and worker are available. Record that configuration alongside the report.

```bash
python load/benchmark.py --mode submission --jobs 200 --concurrency 8 --output load/results/submission-only.json
```

Each actual run records accepted submissions, terminal outcomes, error rate, observed throughput, submission latency and observed end-to-end latency (p50/p95/p99), plus raw timing samples and environment metadata. End-to-end observations include queueing and polling detection delay. Percentiles for successful jobs exclude failures, which remain visible in error rate. Request latency and completion latency are separate measurements. No performance result is supplied as if it had been executed.

For longer soak runs increase `--jobs`; this is a fixed-count run, so record its actual duration. For a stepped spike experiment run a low-concurrency baseline, a higher-concurrency run, then the baseline again and compare backlog and recovery. This simple driver does not implement an open-loop arrival-rate scheduler. Establish a baseline before adding one.

Capture resource and database diagnostics in another terminal during each run:

```bash
docker stats
docker compose exec -T intake-db psql -U intake -d intake -c "SELECT state, wait_event_type, wait_event, count(*) FROM pg_stat_activity GROUP BY 1,2,3;"
docker compose exec -T normalization-db psql -U normalization -d normalization -c "SELECT state, wait_event_type, wait_event, count(*) FROM pg_stat_activity GROUP BY 1,2,3;"
docker compose exec -T intake-db psql -U intake -d intake -c "SELECT count(*), max(CURRENT_TIMESTAMP-created_at) AS oldest_pending FROM outbox WHERE published_at IS NULL;"
docker compose exec -T normalization-db psql -U normalization -d normalization -c "SELECT count(*), max(CURRENT_TIMESTAMP-created_at) AS oldest_pending FROM outbox WHERE published_at IS NULL;"
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
```

These snapshots are supporting evidence, not a complete saturation profiler. Save CPU, memory, database connection counts/waits, queue depth and pending outbox age alongside latency reports. Profile representative queries with `EXPLAIN (ANALYZE, BUFFERS)` against synthetic data before proposing indexes or claiming a database improvement. Record data size and existing indexes.

CI runs a small measurement smoke test and stores its report as an artifact; CI runner contention makes that report unsuitable for universal performance claims. Use dedicated repeatable hardware for resume metrics. An honest claim states hardware, workload, concurrency, sample size, error rate, and measured p95/p99.

Python uses `EHR_INTAKE_URL`, `EHR_NORMALIZATION_URL`, `EHR_API_KEY` from the environment. Compose reads `.env`; Python does not automatically load that file. The default API key is the documented local demo key.
