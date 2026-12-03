package io.github.adarsh.ehr.normalization.web;

import io.github.adarsh.ehr.common.contract.NormalizedPatient;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ResultResponse(UUID jobId, String status, int recordCount, String errorCode,
        String errorMessage, Instant completedAt, String correlationId, List<NormalizedPatient> records) {
    public ResultResponse {
        records = List.copyOf(records);
    }
}
