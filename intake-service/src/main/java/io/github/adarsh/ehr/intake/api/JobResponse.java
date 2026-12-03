package io.github.adarsh.ehr.intake.api;

import java.time.Instant;
import java.util.UUID;

public record JobResponse(UUID jobId, String status, Instant submittedAt, String correlationId,
                          Instant completedAt, Integer recordCount, String errorCode, String errorMessage) {
}
