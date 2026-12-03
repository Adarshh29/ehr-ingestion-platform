package io.github.adarsh.ehr.common.contract;

import java.time.Instant;
import java.util.UUID;

public record IngestionRequested(int schemaVersion, UUID eventId, UUID jobId, String clientId,
        String correlationId, String format, String payload, Instant submittedAt) {}
