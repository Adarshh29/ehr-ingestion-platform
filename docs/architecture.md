# Architecture decisions

## 1. Asynchronous REST submission

The intake API returns 202 after committing a durable job and event. Parsing can proceed while the caller polls a stable job resource. The API does not equate broker acknowledgment with successful normalization. Status is `QUEUED`, `SUCCEEDED` or `FAILED`; a separate `PROCESSING` lease was deliberately omitted because the worker completes one small, bounded job in one transaction.

An idempotency key identifies a logical submission within an authenticated client. A SHA-256 fingerprint of length-delimited format and payload strings detects reuse with different content. Database uniqueness arbitrates races across threads or service replicas. This guarantees one logical job for a retained key; it does not deduplicate identical clinical content submitted under different keys.

## 2. Separate services and data ownership

Intake owns submission identity and a status projection. Normalization owns parser behavior, processed-event receipts, terminal results and patient records. Each has a separate PostgreSQL database/user. There are no cross-service SQL queries or distributed commits.

This boundary is useful for demonstrating independent deployment and consumer scaling. It adds eventual consistency, message contracts and recovery responsibilities that a single process would avoid. The project uses two services because those costs are part of the learning objective, not because every ingestion application needs microservices.

The shared Java module makes one repository easy to build, but its contract dependency still requires coordinated compatibility discipline. Events contain `schemaVersion: 1`; consumers reject unknown versions. A future incompatible change requires a new contract/routing version and a migration strategy rather than changing v1 in place.

## 3. Local transactions plus outboxes

Intake commits job + request outbox. Normalization commits request receipt + result + normalized patients + completion outbox. Intake consumes completion in a transaction that locks the job, validates ownership and checks duplicate receipts before changing terminal state.

The publisher locks one due row with `FOR UPDATE SKIP LOCKED`, publishes a persistent message with mandatory routing, waits up to five seconds for a publisher confirm, and marks the row published only after an ACK with no return. Broker failures retain the row and schedule another attempt, with backoff capped at 60 seconds. The scheduler processes a bounded batch.

Waiting for confirmation holds a database connection and row lock. That is a deliberate simplicity/performance tradeoff in this demo. For higher throughput, measure lock duration and pool saturation before introducing claim leases, batching or CDC-based outbox delivery.

## 4. At-least-once delivery and replay

| Failure point | Durable state | Recovery |
|---|---|---|
| Before submission commit | No accepted job/event | Caller retries the same idempotency key |
| After commit, before HTTP response | Job + event exist | Same key returns original job |
| Broker unavailable during publish | Unpublished outbox remains | Publisher retries when broker returns |
| Publish ACK, process dies before outbox update commits | Broker may hold event; outbox remains pending | Event can be republished; consumer deduplicates |
| Worker fails before DB commit | No partial result/outbox/receipt | Message retries or is dead-lettered after bounded attempts |
| Worker commits, dies before ACK | Complete result + completion outbox exist | Redelivered request has no duplicate business effect |
| Completion delivery is repeated | Terminal status + receipt already exist | Identical completion is harmless; conflicting content is rejected |
| One Patient in a Bundle is invalid | One FAILED result; zero patient rows | Client fixes payload and submits a new logical request |

There is no claim of exactly-once network delivery. Exactly one persisted logical result is achieved within the declared idempotency/deduplication scope. A persistent queue and confirms also do not replace broker replication, storage durability, backups or disaster recovery.

## 5. Error handling and identity

Syntactically valid requests can fail domain validation asynchronously. The normalizer reports a stable safe code/message and emits `FAILED`. Unexpected infrastructure/programming failures roll back, retry three times and are rejected to the dead-letter queue. Unsupported event envelopes also cannot mutate business data.

API keys are mapped to a tenant/client server-side. Ownership predicates apply to both status and result reads. HTTP input bytes are bounded even when Content-Length is absent. Correlation IDs are validated; API errors and message-recovery logs avoid raw payloads and connection secrets. All client-facing errors use safe messages.

The demo does not implement user identity, consent, OAuth/OIDC, fine-grained healthcare authorization or a compliant audit trail. A production adapter would need those capabilities before accepting patient data.

## 6. Scaling and database considerations

Rabbit consumers compete for messages. The local defaults use two consumers, a maximum of four, prefetch eight and a bounded connection pool. Multiple publishers coordinate through PostgreSQL locks. More replicas do not guarantee more throughput: the database, broker and connection pools remain capacity limits.

Indexes support `(client_id, idempotency_key)`, job/result primary keys and due unpublished outbox scans. Real PostgreSQL integration tests validate transaction behavior; in-memory substitutions would not establish those concurrency guarantees. Use `EXPLAIN (ANALYZE, BUFFERS)` against synthetic workloads before claiming index or query-performance improvements.

No Redis cache is included. Job status changes asynchronously and requires a stated staleness policy before caching. PostgreSQL is the source of truth. Add caching only after measurements identify a read bottleneck and the freshness policy is explicit.

## Further work, not completed claims

An OIDC boundary, workload identity between services, TLS, database roles with narrower runtime privileges, outbox/receipt retention, dead-letter reconciliation, schema evolution, a replicated broker, observability dashboards and arrival-rate load/soak testing would extend this project. Cloud deployment is not part of the delivered local implementation.
