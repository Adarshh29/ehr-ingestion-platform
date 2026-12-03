CREATE TABLE normalization_results (
    job_id UUID PRIMARY KEY,
    request_event_id UUID NOT NULL UNIQUE,
    request_hash CHAR(64) NOT NULL,
    client_id VARCHAR(100) NOT NULL,
    correlation_id VARCHAR(80) NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('SUCCEEDED', 'FAILED')),
    record_count INTEGER NOT NULL CHECK (record_count BETWEEN 0 AND 100),
    error_code VARCHAR(64),
    error_message VARCHAR(255),
    completed_at TIMESTAMPTZ NOT NULL,
    completion_event_id UUID NOT NULL UNIQUE,
    CHECK ((status = 'SUCCEEDED' AND record_count > 0 AND error_code IS NULL AND error_message IS NULL)
        OR (status = 'FAILED' AND record_count = 0 AND error_code IS NOT NULL AND error_message IS NOT NULL))
);
CREATE INDEX normalization_results_owner_idx ON normalization_results(client_id, job_id);

CREATE TABLE request_receipts (
    event_id UUID PRIMARY KEY,
    job_id UUID NOT NULL,
    request_hash CHAR(64) NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT request_receipt_result_fk FOREIGN KEY (job_id) REFERENCES normalization_results(job_id)
        DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX request_receipts_job_idx ON request_receipts(job_id);

CREATE TABLE normalized_patients (
    job_id UUID NOT NULL REFERENCES normalization_results(job_id),
    ordinal INTEGER NOT NULL CHECK (ordinal BETWEEN 0 AND 99),
    source_id VARCHAR(64) NOT NULL,
    given_name VARCHAR(100) NOT NULL,
    family_name VARCHAR(100) NOT NULL,
    birth_date DATE,
    gender VARCHAR(16) NOT NULL CHECK (gender IN ('male', 'female', 'other', 'unknown')),
    PRIMARY KEY (job_id, ordinal),
    UNIQUE (job_id, source_id)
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
