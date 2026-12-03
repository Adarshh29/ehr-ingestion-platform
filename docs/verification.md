# Verification record

Verified locally on **3 December 2026 (Asia/Calcutta)**. This record distinguishes executed checks from the Docker/CI scenarios that are supplied but have not run on this machine. The Compose, Testcontainers, live RabbitMQ recovery and end-to-end checks were later run on a personal MacBook Air; see [Personal laptop run](#personal-laptop-run-4-december-2026-asiacalcutta-macbook-air).

## Executed successfully

| Check | Result |
|---|---|
| Maven reactor build and executable service packaging | Passed |
| Java unit tests | **60 passed**, zero failures/errors/skips |
| Real PostgreSQL integration tests | **19 passed**, zero failures/errors/skips |
| Python benchmark unit tests | **5 passed** |
| Real HTTP intake checks | Concurrent idempotency, conflict, tenant isolation, authentication, payload bound and forced process restart passed |
| Maven wrapper | Download/checksum validation and actual test execution passed |
| Configuration checks | Compose/CI YAML parsed; referenced Docker tags/digests checked against the registry |
| Submission measurement | Two 300-job measured runs plus warmup, zero submission errors |

See [Java test summary](evidence/java-tests.json), [live HTTP evidence](evidence/local-http-checks.json), and the two benchmark reports below. Detailed JUnit XML is generated under the modules' `target/surefire-reports` and `target/failsafe-reports` directories when tests run.

The database suite used a real portable PostgreSQL **17.12** server on localhost, with isolated `common_it`, `intake_it` and `normalization_it` schemas. The outbox tests used real PostgreSQL transactions with a controlled mock of RabbitMQ confirmation/return behavior. That verifies database locking/rollback and crash-window replay logic; it does not verify a live broker protocol exchange.

Intake HTTP verification started the packaged service against a separate `ehr_intake_demo` database. Outbox publication and Rabbit consumers were disabled for that run. Thirty-two concurrent submissions using one key returned one job. After forcibly stopping and restarting only that service, the job and key still resolved correctly. The database contained **661 jobs and 661 pending outbox events**: 600 measured jobs, 60 warmups and one logical retry/restart check.

## Measured submission smoke results

| Workload | Accepted | Errors | Accepted jobs/s | Submission p95 | Submission p99 |
|---|---:|---:|---:|---:|---:|
| 300 jobs, concurrency 8, 30 excluded warmups | 300 | 0 | 190.30 | 62.55 ms | 85.86 ms |
| 300 jobs, concurrency 16, 30 excluded warmups | 300 | 0 | 193.67 | 276.24 ms | 306.17 ms |

Reports: [concurrency 8](evidence/submission-c8.json), [concurrency 16](evidence/submission-c16.json).

Environment: Windows 11, Intel Core i7-1370P (20 logical CPUs), approximately 32 GB RAM, Temurin Java **21.0.13.1**, Spring Boot **3.5.16**, PostgreSQL **17.12**, Python **3.12.14**. Client, API and database shared one host. The API used its default 10-connection Hikari pool. Rabbit publishing and consumers were disabled. These very short, roughly 1.5-second measurements cover **HTTP acceptance and database commit only**. They do not establish end-to-end throughput, sustainable capacity, soak stability or a performance improvement. Higher concurrency increased tail latency in this sample with little accepted-throughput change; identifying the bottleneck would require longer controlled runs and resource measurements.

Reproduce acceptance-only measurements with an appropriately configured local intake instance:

```powershell
$env:EHR_INTAKE_URL = 'http://127.0.0.1:18080'
python load/benchmark.py --mode submission --jobs 300 --concurrency 8 --warmup 30 --output load/results/submission-c8.json
```

## Docker and CI verification status

The original Windows machine had no Docker, so the Docker-dependent checks were first run on the personal MacBook Air (see [Personal laptop run](#personal-laptop-run-4-december-2026-asiacalcutta-macbook-air)). These are now verified there: Docker image builds and Compose startup, the Testcontainers PostgreSQL provisioning path, live RabbitMQ publication, consumption, duplicate delivery and poison-message routing, the worker/intake/broker restart and outage scenarios in `scripts/system_test.py --recovery`, and the end-to-end benchmark.

Hosted GitHub Actions passed on 4 December 2026 (Asia/Calcutta), ubuntu-24.04, commit `e2cdd71`: 60 unit and 19 Testcontainers PostgreSQL tests, recovery suite 11/11, and the 100-job end-to-end smoke benchmark with 100 completed and 0 errors ([run 47197924518](https://github.com/Adarshh29/ehr-ingestion-platform/actions/runs/47197924518)). No checks remain pending.

### Intermittent CI failure: abrupt worker restart (fixed)

**What failed.** In [run 47193039716](https://github.com/Adarshh29/ehr-ingestion-platform/actions/runs/47193039716) on the GitHub runner, `test_abrupt_worker_restart_drains_committed_work` raised `TimeoutError: Services did not become healthy: http://127.0.0.1:8081`. The normalization worker stayed down, so the next eight scenarios timed out waiting for jobs and the recovery step ran for 15 minutes before failing. Earlier and later runs of identical code passed.

**Root cause.** The test SIGKILLs the worker about 2 seconds into its startup, then runs `docker compose start normalization`. That command returned success, but the Compose logs show no JVM start between the kill at 20:12:40 UTC and 20:27:36 UTC, when a later scenario started the worker. On the runner, `start` evidently ran while Docker still reported the killed container as running, which makes it a no-op. `restart: unless-stopped` does not revive a manually killed container, so nothing brought it back. The race did not reproduce on the MacBook Air (0 of 5 attempts), so the Docker-side timing is inferred from the CI logs.

**Fix.** Commit `f94464b` adds `wait_not_running` to `scripts/system_test.py`. After the kill, it waits up to 30 seconds for Compose to report the container stopped, failing with a clear error if it does not, before issuing `start`. The scenario still kills the worker mid-startup and still requires all 20 queued jobs to succeed. No timeout or assertion was relaxed. The full recovery suite passed locally (11/11). Hosted CI then passed twice in a row on `f94464b`: attempts 1 and 2 of [run 47196918237](https://github.com/Adarshh29/ehr-ingestion-platform/actions/runs/47196918237).

The CI workflow runs these suites on a Docker-capable runner and archives their results. It does not treat the database integration suite as successful by silently skipping unavailable Docker.

## Personal laptop run: 4 December 2026 (Asia/Calcutta), MacBook Air

All results in this section are **runs on this laptop**. The earlier Windows figures above are a separate baseline.

**Environment.** MacBook Air, Apple M1, 8 GB RAM, macOS 27.2 (arm64). Docker Desktop 29.9.2 (client and server, linux/arm64, LinuxKit kernel 7.0.14, 8 CPUs and about 3.9 GiB allocated to the VM), Docker Compose 5.6.1. Temurin JDK **21.0.12.1** (arm64) and Python **3.10.6** on the host (CI uses 3.12; the stdlib-only scripts ran unchanged). Images built locally for linux/arm64. Client, services, broker and databases shared one host.

**Commands** (project root):

```sh
docker compose config --quiet
docker compose up -d --build --wait --wait-timeout 180
docker compose ps
python3 scripts/system_test.py --recovery
./mvnw -B -ntp -Pintegration verify
python3 -m unittest discover -s load -p "test_*.py"
python3 load/benchmark.py --mode end-to-end --jobs 200 --concurrency 8 --warmup 10 --output load/results/personal-c8.json
```

**Fix applied: RabbitMQ first boot on a fresh volume.** The first `up` left RabbitMQ unhealthy, then restarted, so intake and normalization never started. The logs showed `Error when reading /var/lib/rabbitmq/.erlang.cookie: eacces` followed by `BOOT FAILED`. The container exited with code 0, was not OOM-killed, and restarted once. The image symlinks `/root/.erlang.cookie` to `/var/lib/rabbitmq/.erlang.cookie`, and the Compose healthcheck ran `rabbitmq-diagnostics` as root. On a new volume the healthcheck's CLI created the cookie as root with mode 0400 before the slow-booting server created it, so the server (user `rabbitmq`) could not read it. On restart the entrypoint chowns non-`rabbitmq` files, which explains why the second boot succeeded and why the cookie was left as `rabbitmq:root`. The change was one line in `compose.yaml`: the healthcheck now runs `su-exec rabbitmq rabbitmq-diagnostics -q ping`. Three cold boots on fresh throwaway volumes (a separate Compose project) each had zero restarts and a `rabbitmq:rabbitmq` cookie. The race only affects a brand-new `rabbitmq-data` volume. Original log: [first-boot log](evidence/macbook-air-rabbitmq-first-boot-eacces.log).

| Check (this laptop) | Result |
|---|---|
| Compose startup after the fix | All five services healthy: intake, normalization, intake-db, normalization-db, rabbitmq ([status](evidence/macbook-air-compose-status.txt)) |
| Sample FHIR patient (`samples/patient.json`) | Job `8ecf25f8-6763-4a6f-8f97-d061615e8b4c` reached `SUCCEEDED` with recordCount 1 (synthetic-patient-001) |
| `system_test.py --recovery` | `recoveryEnabled: true`, 11 run, 11 passed, 0 failures/errors/skips, 41.4 s ([JSON](evidence/macbook-air-system-tests.json), [XML](evidence/macbook-air-system-tests.xml)) |
| Python benchmark unit tests | 5 passed |
| `./mvnw -B -ntp -Pintegration verify` (Temurin 21.0.12.1 arm64) | BUILD SUCCESS in 1:21. 60 Java unit tests and 19 PostgreSQL integration tests, with the databases provisioned by Testcontainers through Docker Desktop, 0 failures/errors/skips (per-module reports in `*/target/surefire-reports` and `*/target/failsafe-reports`, regenerated on each build) |
| End-to-end benchmark, 200 jobs, concurrency 8, 10 warmups | `completionMeasured: true`, 200/200 SUCCEEDED, error rate 0.0 ([report](evidence/macbook-air-end-to-end-c8.json)) |

**Recovery scenarios observed:**

* *Duplicate broker delivery.* The test replayed a completed job's request under a new event ID, then published that exact event a second time. Receipts reached 2 and stayed at 2. Results, patients and completion outbox rows each stayed at 1, and the result body did not change.
* *Poison message.* A `schemaVersion: 999` envelope arrived on `ehr.normalization.v1.dead` with an `x-death` reason of `rejected` from the work queue and stored no result. A valid job submitted afterwards succeeded.
* *Queued job across worker and intake restarts.* With normalization stopped, a job was accepted as `QUEUED`. It was still `QUEUED` after an intake restart, and resubmitting with the same key returned the same job ID. Once the worker started, the job succeeded.
* *Abrupt worker restart.* 20 jobs were queued while the worker was stopped. The worker was started, then SIGKILLed 2 s later and started again. All 20 jobs succeeded, and every idempotent resubmission returned the original job ID. The exact point of the kill is nondeterministic.
* *Broker outage.* With RabbitMQ stopped, intake still accepted the job (`QUEUED`), and a same-key retry returned the same ID. After RabbitMQ started, the outbox published the job and it reached `SUCCEEDED`.

**End-to-end benchmark (this laptop). Not comparable with the submission-only figures above.**

| Workload | Successful | Error rate | Completed jobs/s | Submission p95 | End-to-end p95 | End-to-end p99 |
|---|---:|---:|---:|---:|---:|---:|
| 200 jobs, closed-loop submit-and-poll, c8, 100 ms poll | 200 | 0.0 | 10.20 | 27.24 ms | 1156.09 ms | 1177.31 ms |

This is a closed-loop measurement, so throughput is roughly 8 users divided by the 0.77 s mean completion time. It is not maximum capacity. Completion latency (min 440 ms, p50 569 ms) is dominated by the default 500 ms outbox poll delay (`ehr.outbox.poll-delay-ms`), which applies to both the request hop and the completion hop, plus the client's 100 ms polling.
