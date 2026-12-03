# Operating the local demo

Use only synthetic records. `docker compose up -d --build --wait` starts the scoped project. `docker compose down` preserves data. The recovery tests deliberately stop and kill containers in this project; do not point them at shared infrastructure.

## Check progress

```sh
docker compose ps
docker compose logs --tail=100 intake normalization
docker compose exec -T intake-db psql -U intake -d intake -c "SELECT status, count(*) FROM ingestion_job GROUP BY status;"
docker compose exec -T intake-db psql -U intake -d intake -c "SELECT count(*), min(created_at), max(attempts) FROM outbox WHERE published_at IS NULL;"
docker compose exec -T normalization-db psql -U normalization -d normalization -c "SELECT count(*), min(created_at), max(attempts) FROM outbox WHERE published_at IS NULL;"
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
```

Use queue age/backlog, unpublished outbox age, dead-letter counts, HTTP error/latency metrics, JVM memory and Hikari connection-pool utilization together. A healthy HTTP endpoint alone does not prove the event pipeline is draining. API readiness deliberately does not require RabbitMQ so durable submission/status can remain available during a broker outage.

The dead-letter queues are `ehr.normalization.v1.dead` and `ehr.completions.v1.dead`. A job whose request is dead-lettered can remain `QUEUED`. There is no automatic reconciliation daemon or silent infinite consumer retry. The producer's outbox retry is separate and continues until publication succeeds.

## Recovery procedure

1. Find the affected job/event IDs and inspect queue/outbox metadata. Avoid copying source payloads into logs or tickets.
2. Restore database/broker availability or fix the specific consumer/configuration defect.
3. Restart the affected service. Pending outboxes retry automatically; unacknowledged messages can be redelivered.
4. For a dead-lettered delivery, inspect the cause and deliberately republish the **unchanged** original event to its original routing key after fixing the fault. Preserve event/job/client identity. Do not repeatedly requeue poison content or manually alter terminal results.
5. Verify status, result ownership and row counts. Replay is safe within the tested deduplication scope, but conflicting content is rejected.

The project does not provide an automated DLQ replay endpoint. Broker management access is administrative. Changing a failed domain payload is a new request with a new idempotency key, not a replay of the same event.

## Data lifetime

Jobs, normalized synthetic patients, receipt IDs and outbox rows persist across restarts. The demo has no retention scheduler. Retaining idempotency keys indefinitely provides a simple demo guarantee; deleting them changes the duplicate-protection window. Outbox payloads and dead letters can retain source messages. Define retention, audit, erasure and replay windows together before adding real data.

Both database containers are isolated, but their demo users are initialized by the official Postgres image and have broad privileges within their own instance. Production should separate migration/admin users from runtime users and implement backups and restore drills.

## Security boundary

Ports bind to `127.0.0.1`. Do not expose this Compose configuration publicly. Demo keys, broker passwords and database passwords are examples. Actuator metrics/health are local administrative surfaces. Network encryption, secret rotation, consent, OIDC and compliance controls are outside this deliverable.
