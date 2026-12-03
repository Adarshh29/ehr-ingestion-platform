# System and recovery tests

Run from the repository root after `docker compose up -d --build --wait`:

```bash
python scripts/system_test.py
python scripts/system_test.py --recovery
```

The first command checks HTTP submission/status/results, FHIR and HL7 examples, 32 concurrent retries of one idempotency key, conflicting reuse, tenant separation, input limits and failure without partial Bundle results. Recovery/broker tests are explicitly marked skipped unless `--recovery` is supplied.

The second command additionally operates this repository's **local Compose demo**:

- Stops the normalization worker, submits work, restarts intake and verifies the queued job survives before restarting the worker.
- Kills and restarts the worker abruptly while draining queued work. The exact interruption point is nondeterministic; controlled transaction rollback is also covered by the services' database integration tests.
- Stops RabbitMQ, submits durable work successfully, restores RabbitMQ and verifies eventual completion.
- Publishes duplicate request deliveries and checks one normalized result, patient and completion outbox event remain.
- Sends an unsupported message schema version, locates its unique message ID in the dead-letter queue after bounded retries, and verifies the worker still handles a valid job.

Recovery tests restore stopped services in `finally` blocks and never remove volumes. Run against synthetic test data only. The dead-letter inspection uses a bounded management `get` with `ack_requeue_true`, so it does not acknowledge or remove messages. Its synthetic poison message remains as observable evidence. Repeated runs accumulate these test messages; use a disposable demo instance for CI. More than 500 pre-existing dead letters can make the bounded inspection fail.

Output is saved as JSON and JUnit XML in `system-tests/results/`. A nonzero exit means a failed check. Missing Docker, unavailable services and timeouts are failures, not successful test results. The GitHub workflow runs both database integration tests and the full `--recovery` suite.

Python scripts read API URLs/keys from environment variables documented in `.env.example`; they do not load `.env` automatically. Tests expect the supplied two demo identities (`demo-client`, `other-client`). Broker checks use `RABBITMQ_USER`, `RABBITMQ_PASSWORD` and `RABBITMQ_MANAGEMENT_PORT`. This suite is intended for the supplied local Compose topology, not a production deployment.

The Java `system-tests` module is an aggregator placeholder so the Maven reactor and Docker build share one module layout. Maven's `integration` profile runs the service PostgreSQL integration tests; **Maven alone does not execute this Python black-box suite**. CI and the commands above invoke it explicitly.
