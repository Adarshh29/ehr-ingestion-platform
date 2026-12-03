# Measurement guide

Start the full Compose project, wait for health, run the system suite, and only then benchmark it. Use generated synthetic records. Do not present measurements from this demo as employment or production results.

```sh
python load/benchmark.py --jobs 200 --concurrency 8 --warmup 10 --output load/results/run-c8.json
python load/benchmark.py --jobs 200 --concurrency 16 --warmup 10 --output load/results/run-c16.json
```

The result records the workload, execution environment, error counts, percentile calculations and elapsed time. The producer waits for each logical job in the default full-pipeline mode, so this is a closed-loop concurrency test. Polling adds client-observed delay to completion measurements. Tail latency from a small sample is not a dependable capacity forecast.

For a useful experiment:

1. Keep hardware, Docker memory limits, image versions, payload shape and warmup constant.
2. Sweep concurrency gradually; record HTTP submission latency separately from completion latency.
3. Inspect queue depth, outbox age, connection-pool waiters, CPU/memory and PostgreSQL activity during the run.
4. Repeat the same run. Explain variance rather than selecting only the fastest result.
5. Only make an optimization claim after a controlled before/after experiment with the same workload.

Submission-only testing measures HTTP acceptance plus PostgreSQL durability with queued work. It does not establish parser throughput, RabbitMQ capacity, completion latency or sustainable long-running system throughput. Do not mix those results with end-to-end results.

CI runs a small benchmark as an executable smoke test and archives its actual output; it does not enforce a hardware-independent throughput threshold. CI runner performance varies. A future open-loop arrival-rate harness, longer spike/soak runs and explicit database saturation measurements would support stronger capacity analysis.
