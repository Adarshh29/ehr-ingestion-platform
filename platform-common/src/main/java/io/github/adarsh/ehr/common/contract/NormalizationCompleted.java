package io.github.adarsh.ehr.common.contract;

import java.time.Instant;
import java.util.UUID;

public record NormalizationCompleted(int schemaVersion, UUID eventId, UUID jobId, String clientId,
        String correlationId, String status, int recordCount, String errorCode,
        String errorMessage, Instant completedAt) {}
