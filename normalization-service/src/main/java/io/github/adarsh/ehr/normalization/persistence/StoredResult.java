package io.github.adarsh.ehr.normalization.persistence;

import java.time.Instant;
import java.util.UUID;

public record StoredResult(UUID jobId, UUID requestEventId, String requestHash, String clientId,
        String correlationId, String status, int recordCount, String errorCode, String errorMessage,
        Instant completedAt, UUID completionEventId) {
}
