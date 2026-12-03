package io.github.adarsh.ehr.intake.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.adarsh.ehr.common.contract.NormalizationCompleted;
import io.github.adarsh.ehr.intake.api.JobResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.temporal.ChronoUnit;
import java.util.Objects;

@Service
public class CompletionService {
    private final JobRepository jobs;
    private final ObjectMapper mapper;

    public CompletionService(JobRepository jobs, ObjectMapper mapper) {
        this.jobs = jobs;
        this.mapper = mapper;
    }

    @Transactional
    public void accept(NormalizationCompleted event) {
        validate(event);
        StoredJob stored = jobs.lock(event.jobId());
        if (!stored.clientId().equals(event.clientId()) || !stored.response().correlationId().equals(event.correlationId())) {
            throw new IllegalArgumentException("Completion identity mismatch");
        }
        String fingerprint = fingerprint(event);
        var prior = jobs.completionFingerprint(event.eventId());
        if (prior.isPresent()) {
            if (!prior.get().equals(fingerprint)) throw new IllegalArgumentException("Completion event identity reused");
            return;
        }
        if (stored.response().status().equals("QUEUED")) {
            jobs.complete(event);
        } else if (!sameOutcome(stored.response(), event)) {
            throw new IllegalArgumentException("Conflicting terminal completion");
        }
        jobs.recordCompletion(event.eventId(), event.jobId(), fingerprint);
    }

    private static boolean sameOutcome(JobResponse job, NormalizationCompleted event) {
        return job.status().equals(event.status()) && job.recordCount() == event.recordCount()
                && job.completedAt().equals(event.completedAt().truncatedTo(ChronoUnit.MICROS))
                && Objects.equals(job.errorCode(), event.errorCode()) && Objects.equals(job.errorMessage(), event.errorMessage());
    }

    private String fingerprint(NormalizationCompleted event) {
        try {
            return RequestFingerprint.sha256(mapper.writeValueAsString(event));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid completion event");
        }
    }

    private static void validate(NormalizationCompleted e) {
        if (e == null || e.schemaVersion() != 1 || e.eventId() == null || e.jobId() == null
                || e.clientId() == null || e.correlationId() == null || e.completedAt() == null) {
            throw new IllegalArgumentException("Invalid completion envelope");
        }
        boolean success = "SUCCEEDED".equals(e.status()) && e.recordCount() >= 1 && e.recordCount() <= 100
                && e.errorCode() == null && e.errorMessage() == null;
        boolean failed = "FAILED".equals(e.status()) && e.recordCount() == 0 && e.errorCode() != null
                && e.errorCode().matches("[A-Z0-9_]{1,80}") && e.errorMessage() != null
                && !e.errorMessage().isBlank() && e.errorMessage().length() <= 255;
        if (!success && !failed) throw new IllegalArgumentException("Invalid completion outcome");
    }
}
