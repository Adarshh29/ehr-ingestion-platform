# EHR Ingestion Platform

[![Build and recovery verification](https://github.com/Adarshh29/ehr-ingestion-platform/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Adarshh29/ehr-ingestion-platform/actions/workflows/ci.yml)

A backend engineering portfolio project built from scratch with Java 21, Spring Boot, PostgreSQL and RabbitMQ. It accepts **synthetic** patient messages, creates durable ingestion jobs, normalizes a bounded FHIR/HL7 subset, and exposes job status and results through REST APIs.

The engineering focus is concurrent idempotency, database transactions, asynchronous delivery, tenant isolation and recovery. This is a personal project, unrelated to my employment. It is not a clinical system or a complete FHIR server.

## Highlights

* **Architecture:** two Spring Boot services (intake API and normalization worker), each with its own PostgreSQL database, connected through RabbitMQ.
* **Transactional outbox:** business rows and outgoing events commit in one local transaction, so an accepted job is never stranded or published for a rolled-back write.
* **Idempotency:** a tenant-scoped `Idempotency-Key` backed by a unique constraint returns the original job on retries, including 32 concurrent duplicates; changed content returns 409.
* **Publisher confirms:** a broker ack *and* the absence of a mandatory-routing return are both required before an outbox row is marked published.
* **Commit before ack:** consumers acknowledge a delivery only after their database commit, and durable receipts make redelivery harmless.
* **Dead-lettering:** unexpected failures retry with bounded backoff, then move to a dead-letter queue; invalid clinical content becomes a durable `FAILED` result.
* **Tenant isolation:** the owner is derived from the API key, every read is owner-scoped, and another client's jobs return 404.

## Verified results

| Check | Result |
|---|---|
| Java unit tests | 60 passed |
| PostgreSQL integration tests (Testcontainers) | 19 passed against real PostgreSQL |
| Fault-injection recovery scenarios (`system_test.py --recovery`) | 11/11 passed: duplicate delivery, poison message, worker SIGKILL, worker/intake restart, broker outage |
| End-to-end benchmark, 200 jobs, concurrency 8 | 200/200 jobs succeeded, 0% errors, end-to-end p95 1.16 s |
| Continuous integration | Every push runs the unit, Testcontainers and full Compose recovery suites on GitHub Actions |

End-to-end latency includes the default 500 ms outbox polling on both hops and a closed-loop client; it is not a capacity figure. Machine details, commands, raw reports and the separately labelled submission-only measurements are in the [verification record](docs/verification.md).

## Architecture

```mermaid
flowchart LR
    client["Client"] -->|"POST job or GET status"| intake["Intake API · 8080"]
    intake <-->|"Jobs, receipts and request outbox"| intakeDb[("Intake PostgreSQL")]
    intake -->|"Confirmed request publication"| requests["RabbitMQ request queue"]
    requests -->|"Deliver request"| worker["Normalization service · 8081"]
    worker <-->|"Receipts, patients, results and completion outbox"| resultDb[("Normalization PostgreSQL")]
    worker -->|"Confirmed completion publication"| completions["RabbitMQ completion queue"]
    completions -->|"Update job status"| intake
    client -->|"GET result by job ID"| worker
```

In plain text, the write path is **client → intake transaction → request queue → normalization transaction → completion queue → intake status update**. Each service accesses its own PostgreSQL database. The worker's public HTTP endpoint serves completed results. Its message listener does the ingestion work. Two Java applications, two database containers and one broker make up the deployment.

```mermaid
sequenceDiagram
    participant C as Client
    participant I as Intake
    participant D as Intake DB
    participant Q as RabbitMQ
    participant W as Worker
    participant R as Result DB
    C->>I: POST payload and idempotency key
    I->>D: Commit job and request outbox together
    I-->>C: 202, jobId and Location
    I->>Q: Publish request from outbox
    Q-->>I: Confirm publication
    Q->>W: Deliver ingestion request
    W->>R: Commit receipt, result, patients and completion outbox
    W-->>Q: Acknowledge request after commit
    W->>Q: Publish completion from outbox
    Q->>I: Deliver completion
    I->>D: Lock job, validate identity, commit terminal status and receipt
    C->>I: GET job status
    C->>W: GET normalized result
```

## Quick start

Install Docker Desktop with Linux containers and Docker Compose v2. Python 3.11+ is needed for the demo, system tests and benchmark; host Java is optional when building with Docker. Allow approximately 4 GB of available memory and several GB of disk space for images.

On macOS or Linux, from this directory:

```sh
cp .env.example .env
docker compose up -d --build --wait --wait-timeout 180
python3 scripts/system_test.py --recovery
```

The first build downloads images and Java dependencies. `--recovery` deliberately stops, kills and restarts this project's containers to exercise failure handling; leave it off to run only the API contract checks.

**Windows:** in PowerShell use `Copy-Item .env.example .env`, then the same `docker compose` command, then `python scripts/system_test.py --recovery` (or `py -3`). `./scripts/start.ps1` and `./scripts/demo.ps1` wrap startup and a demo submission.

| Component | Local URL | Responsibility |
|---|---|---|
| Intake API | http://localhost:8080 | Submission, idempotency, durable job status |
| Normalization API | http://localhost:8081 | Normalized results owned by the requesting client |
| RabbitMQ management | http://localhost:15672 | Queue depth, redelivery and dead-letter inspection |
| Health | `/actuator/health` on either API | Application/database health |
| Prometheus metrics | `/actuator/prometheus` on either API | HTTP, JVM and connection-pool telemetry |

Compose exposes ports only on localhost. The two databases have separate containers, users and volumes, and no published host ports. Local demo keys and broker credentials are in `.env.example`; they are public demo values, not production secrets. The application refuses an empty API-key configuration.

Stop with `docker compose down` or `./scripts/stop.ps1`. Volumes remain so jobs survive restarts. Removing volumes deletes demo data; it is intentionally not the default stop behavior.

## Try the REST contract

All `/v1/*` routes require `X-API-Key`. Authentication derives the owner from the key; a caller-supplied `X-Client-ID` does not grant access. Use `local-demo-key` for the demo client or `local-other-key` for the isolation checks.

### Try it with curl

With the stack running, submit a synthetic FHIR patient, then read its status and normalized result:

```sh
JOB_ID=$(curl -s http://localhost:8080/v1/ingestion-jobs \
  -H 'X-API-Key: local-demo-key' \
  -H 'Idempotency-Key: curl-demo-001' \
  -H 'Content-Type: application/json' \
  -d '{"format":"FHIR_JSON","payload":"{\"resourceType\":\"Patient\",\"id\":\"synthetic-curl-001\",\"name\":[{\"family\":\"Example\",\"given\":[\"Alex\"]}],\"birthDate\":\"1990-04-17\",\"gender\":\"unknown\"}"}' \
  | python3 -c 'import json, sys; print(json.load(sys.stdin)["jobId"])')
echo "$JOB_ID"

# Job status from intake: QUEUED, then SUCCEEDED or FAILED
curl -s -H 'X-API-Key: local-demo-key' "http://localhost:8080/v1/ingestion-jobs/$JOB_ID"; echo

# Normalized result from the worker (404 until normalization commits)
sleep 2
curl -s -H 'X-API-Key: local-demo-key' "http://localhost:8081/v1/results/$JOB_ID"; echo
```

Running the submit command again with the same `Idempotency-Key` returns the same job ID.

On Windows PowerShell:

```powershell
$headers = @{ 'X-API-Key' = 'local-demo-key'; 'Idempotency-Key' = 'patient-demo-001' }
$patient = '{"resourceType":"Patient","id":"synthetic-001","name":[{"family":"Example","given":["Alex"]}],"birthDate":"1990-01-02","gender":"unknown"}'
$body = @{ format = 'FHIR_JSON'; payload = $patient } | ConvertTo-Json -Compress
$job = Invoke-RestMethod -Method Post -Uri http://localhost:8080/v1/ingestion-jobs -Headers $headers -ContentType application/json -Body $body
$job
Invoke-RestMethod -Uri "http://localhost:8080/v1/ingestion-jobs/$($job.jobId)" -Headers $headers
Invoke-RestMethod -Uri "http://localhost:8081/v1/results/$($job.jobId)" -Headers $headers
```

The result endpoint returns 404 until normalization commits. Poll status until `SUCCEEDED` or `FAILED` before requesting the result. `scripts/demo.ps1` handles polling. Sample files in `samples/` contain invented records only.

| Request | Behavior |
|---|---|
| `POST /v1/ingestion-jobs` | Accepts `{"format":"FHIR_JSON" or "HL7_V2","payload":"..."}`; returns 202, job metadata and `Location` |
| `GET /v1/ingestion-jobs/{jobId}` | Owner-scoped job status, timestamps, record count and safe failure information |
| `GET /v1/results/{jobId}` on port 8081 | Owner-scoped terminal result and normalized patient array |

`Idempotency-Key` is required on submission: 1–128 characters from `[A-Za-z0-9._:-]`. Within one client, the same key and exact format/payload return the original job. A different payload with that key returns 409. Whitespace changes inside the payload string count as a different request. Different clients can use the same key independently. Replaying a completed request returns its current terminal status with the same job ID.

The HTTP envelope is capped at 128 KiB, including JSON escaping/metadata. Malformed envelopes return 400; unsupported content types return 415; oversized requests return 413. Invalid clinical-subset content accepted into a job produces a durable `FAILED` result. Authentication failures return 401; another client's resources return 404. Errors use Problem Details and do not return internal exception messages. Optional `X-Correlation-ID` is validated and propagated.

The machine-readable contract is in [OpenAPI](docs/openapi.yaml).

## Design decisions and failure behavior

Each service is independently deployable and reads only its own database. The shared module contains versioned event records, messaging infrastructure and API identity handling, not cross-service database access. See [architecture decisions and failure behavior](docs/architecture.md).

* A unique `(client_id, idempotency_key)` constraint resolves concurrent requests. `INSERT ... ON CONFLICT DO NOTHING` followed by a read in the same transaction returns the winner without querying an aborted transaction.
* Local business writes and an outbox entry commit together. Publisher confirms plus mandatory routing detect broker rejection and unroutable events. `FOR UPDATE SKIP LOCKED` permits multiple publishers without selecting the same pending row concurrently.
* Delivery is **at least once**. A crash between broker acknowledgment and database commit can duplicate a message. Consumers deduplicate durable event IDs and job IDs; terminal results cannot be overwritten by conflicting events.
* Invalid domain content produces a `FAILED` completion atomically. Unexpected failures roll back, retry three times with bounded backoff, then go to a dead-letter queue. They do not silently mark a job successful.
* Consumer acknowledgment follows database commit. The status view is eventually consistent with normalization's result; there is no distributed transaction across services.

## Supported payload subset

* **FHIR JSON:** a `Patient` or a `Bundle` with `type: collection` and 1–100 inline Patients. Requires a valid source ID and family name; selects the first name entry and first given name. Validates a full `YYYY-MM-DD` birth date when supplied and the supported gender values. Duplicate IDs in one Bundle fail the whole job. External references are not resolved.
* **HL7 v2:** one ADT A01/A04/A08 message, versions 2.3–2.8, standard delimiters, one PID segment. Extracts PID-3 ID, PID-5 family/given name, PID-7 date and PID-8 sex. Repeated identifiers/names and escape-based name encodings are outside this parser's subset.

These constraints are deliberately narrower than the standards. No clinical decision-making, real patient data, external EHR connectivity or certification is claimed.

## Build and test

With JDK 21 on `JAVA_HOME`:

```powershell
.\mvnw.cmd -B -ntp verify
.\mvnw.cmd -B -ntp -Pintegration verify
python -m unittest discover -s load -p 'test_*.py' -v
python scripts/system_test.py --recovery
```

Use `chmod +x mvnw` and `./mvnw` on macOS/Linux. Maven is pinned by the wrapper; no system Maven installation is needed. The integration profile starts real PostgreSQL with Testcontainers and **requires Docker**; it fails rather than silently skipping when Docker is absent. The normal build runs unit tests and packages both executable services.

The database suites can alternatively use a dedicated disposable PostgreSQL database:

```powershell
.\mvnw.cmd -B -ntp -Pintegration verify '-Dehr.test.jdbc-url=jdbc:postgresql://localhost:55432/ehr_test' '-Dehr.test.db-user=ehr_test' '-Dehr.test.db-password=YOUR_LOCAL_TEST_PASSWORD'
```

Use only a test database: the suites create isolated schemas and truncate their test tables. See each service's integration test for the exact schema. No production database should be supplied.

Tests cover API authentication/ownership, validation, concurrent duplicates/conflicts, transactional rollback, duplicate and conflicting completions, all-or-nothing normalization, parser edge cases, publisher acknowledgment/return handling, and the HTTP-to-message workflow. `--recovery` additionally stops/restarts demo services and the broker; use it only against this Compose project. CI runs the unit, PostgreSQL and full Compose suites on every push, then archives test reports and a small benchmark report.

## Reproducible measurements

With the Compose application running:

```powershell
python load/benchmark.py --jobs 200 --concurrency 8 --warmup 10 --output load/results/run-c8.json
python load/benchmark.py --jobs 200 --concurrency 16 --warmup 10 --output load/results/run-c16.json
```

The harness uses generated synthetic patients, records actual latency percentiles, errors, throughput and environment details, and saves JSON. Compare the same workload, warmup, hardware and versions across runs. Submission latency and end-to-end completion latency mean different things; report both separately. This closed-loop harness is useful for reproducible experiments, not a substitute for sustained arrival-rate, soak or production-capacity testing. See [measurement guide](docs/measurement.md) and [verification record](docs/verification.md).

## Operational scope

This localhost demo has one broker and no automatic failover, TLS, OIDC, secrets manager, audit export, backup automation or retention scheduler. Queue/outbox tables and dead-letter messages may contain synthetic source payloads. Retention must be designed before introducing real data. Administrative metrics are intended for the local/internal network, and demo API keys are not a production identity system.

Jobs can remain `QUEUED` when infrastructure is unavailable or a delivery has exhausted retries into a dead-letter queue. Monitor pending outboxes, queue age and dead letters rather than interpreting `QUEUED` as guaranteed near-term progress. See [operations and recovery](docs/operations.md). Avoid adding Redis to cache status merely for a technology keyword: this workflow first needs explicit freshness/retention requirements.

## Repository map

| Path | Contents |
|---|---|
| `intake-service/` | Submission/status API, idempotency, completion consumption, migrations and tests |
| `normalization-service/` | FHIR/HL7 subset parsing, deduplicated results, migrations and tests |
| `platform-common/` | Event contracts, outbox publisher, Rabbit topology, API identity and tests |
| `compose.yaml`, `Dockerfile` | Separate service builds and durable local dependencies |
| `scripts/`, `samples/` | Demo client, recovery/system tests and synthetic examples |
| `load/` | Reproducible benchmark and metric calculation tests |
| `.github/workflows/ci.yml` | Build, integration/recovery checks and report artifacts |
| `docs/` | Design decisions, operations, measurements and verification |
