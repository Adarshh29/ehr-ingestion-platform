CREATE TABLE ingestion_job (
    job_id UUID PRIMARY KEY,
    client_id VARCHAR(100) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_fingerprint CHAR(64) NOT NULL,
    format VARCHAR(20) NOT NULL CHECK (format IN ('FHIR_JSON', 'HL7_V2')),
    correlation_id VARCHAR(80) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'SUCCEEDED', 'FAILED')),
    submitted_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    record_count INTEGER,
    error_code VARCHAR(80),
    error_message VARCHAR(255),
    UNIQUE (client_id, idempotency_key),
    CHECK ((status = 'QUEUED' AND completed_at IS NULL AND record_count IS NULL AND error_code IS NULL AND error_message IS NULL)
        OR (status = 'SUCCEEDED' AND completed_at IS NOT NULL AND record_count BETWEEN 1 AND 100 AND error_code IS NULL AND error_message IS NULL)
        OR (status = 'FAILED' AND completed_at IS NOT NULL AND record_count = 0 AND error_code IS NOT NULL AND error_message IS NOT NULL))
);
CREATE INDEX ingestion_job_client_idx ON ingestion_job (client_id, submitted_at);

CREATE TABLE consumed_completion (
    event_id UUID PRIMARY KEY,
    job_id UUID NOT NULL REFERENCES ingestion_job(job_id),
    event_fingerprint CHAR(64) NOT NULL,
    consumed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE outbox (
    event_id UUID PRIMARY KEY,
    routing_key VARCHAR(100) NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at TIMESTAMPTZ,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_error VARCHAR(255)
);
CREATE INDEX outbox_pending_idx ON outbox(next_attempt_at, created_at) WHERE published_at IS NULL;
