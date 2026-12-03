# Intake service

Owns submission identity and public job status. Its PostgreSQL database contains `ingestion_job`, `consumed_completion`, and `outbox`; it never queries normalization tables.

## REST contract

`POST /v1/ingestion-jobs` requires `X-API-Key`, `Idempotency-Key`, and an `application/json` body:

```json
{"format":"FHIR_JSON","payload":"{\"resourceType\":\"Patient\",\"id\":\"synthetic-1\",\"name\":[{\"family\":\"Example\",\"given\":[\"Demo\"]}]}"}
```

Supported formats are `FHIR_JSON` and `HL7_V2`. Structural/domain validation of the healthcare payload happens asynchronously. Successful admission returns `202 Accepted` with the job ID, timestamps, current status, correlation ID and `Location`. A retry can return an already completed job with the same ID. It never schedules new processing for the same accepted identity.

The idempotency key is scoped to the authenticated client, lasts as long as its job row, and permits 1–128 letters, digits, dots, underscores, colons or hyphens. The fingerprint covers the format and exact decoded payload string. Changes to whitespace *inside* a FHIR payload count as different content. Identical retries reuse the first job and its original correlation ID. Reusing a key with changed content returns `409 Conflict`.

`GET /v1/ingestion-jobs/{jobId}` returns `QUEUED`, `SUCCEEDED` or `FAILED`, with completion metadata and safe domain errors when applicable. The raw request payload is never returned. Another client's job and a nonexistent job both return `404`. Client identity comes from the API-key mapping; `X-Client-ID` has no authority.

Admission failures return Problem Details: `400` for invalid envelopes/headers, `401` for authentication, `413` for oversized bodies, `415` for unsupported media, and `503` for unavailable storage. Retry storage/transport failures with the **same** key and payload.

## Consistency and recovery

At PostgreSQL's default `READ COMMITTED` isolation, `INSERT … ON CONFLICT DO NOTHING` waits for a concurrent winner. A subsequent query observes that committed job. The unique `(client_id, idempotency_key)` constraint is the authority; no process-local lock or check-before-insert race is used.

The new job and request-outbox row share one transaction. Broker outages do not prevent admission while PostgreSQL remains available. The publisher delivers with at-least-once semantics, so duplicate consumption is part of the design.

Completion processing locks the job row and commits the terminal transition together with an event fingerprint. Duplicate events are harmless. Reused event IDs, owner/correlation mismatches, unknown jobs and conflicting terminal outcomes fail without changing the job. The shared listener retries boundedly and dead-letters unresolved events; operators must diagnose them before replay. A job can therefore remain `QUEUED` while a message awaits recovery; this minimal status model intentionally does not invent a reliable `PROCESSING` state.

## Tests

Unit tests cover real HTTP filtering and request validation, authenticated ownership, conflicting retries and fingerprint semantics. `IntakePostgresIT` exercises concurrent duplicate submissions, owner scoping, real PostgreSQL rollback when an outbox insert fails, and completion deduplication/conflict protection.

Run from the reactor root with `./mvnw -pl intake-service -am verify`. Add `-Pintegration` for PostgreSQL tests; Docker is required by default. For an existing disposable PostgreSQL instance, provide `-Dehr.test.jdbc-url=jdbc:postgresql://127.0.0.1:5432/testdb`, `-Dehr.test.db-user=...`, and `-Dehr.test.db-password=...`. Tests create/use the dedicated `intake_it` schema and truncate only that schema's test tables. Never target a business database.
