package io.github.adarsh.ehr.normalization.service;

import io.github.adarsh.ehr.common.contract.IngestionRequested;
import io.github.adarsh.ehr.common.contract.NormalizationCompleted;
import io.github.adarsh.ehr.common.contract.NormalizedPatient;
import io.github.adarsh.ehr.common.messaging.MessagingNames;
import io.github.adarsh.ehr.common.messaging.OutboxStore;
import io.github.adarsh.ehr.normalization.domain.InvalidPayloadException;
import io.github.adarsh.ehr.normalization.domain.PatientNormalizer;
import io.github.adarsh.ehr.normalization.persistence.NormalizationRepository;
import io.github.adarsh.ehr.normalization.persistence.StoredResult;
import io.github.adarsh.ehr.normalization.web.ResultResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class NormalizationService {
    private final NormalizationRepository repository;
    private final PatientNormalizer normalizer;
    private final OutboxStore outbox;
    private final Clock clock;

    public NormalizationService(NormalizationRepository repository, PatientNormalizer normalizer,
            OutboxStore outbox, Clock clock) {
        this.repository = repository;
        this.normalizer = normalizer;
        this.outbox = outbox;
        this.clock = clock;
    }

    /** Listener ACK follows this method's commit. Unexpected failures roll back every local effect. */
    @Transactional
    public void process(IngestionRequested request) {
        validateEnvelope(request);
        String fingerprint = fingerprint(request);
        if (!repository.claimEvent(request.eventId(), request.jobId(), fingerprint)) {
            NormalizationRepository.Receipt previous = repository.receipt(request.eventId());
            if (!previous.jobId().equals(request.jobId()) || !previous.requestHash().equals(fingerprint)) {
                throw new ConflictingRequestException();
            }
            return;
        }

        Optional<StoredResult> previous = repository.find(request.jobId());
        if (previous.isPresent()) {
            ensureIdentical(previous.get(), request, fingerprint);
            return;
        }

        List<NormalizedPatient> patients;
        String errorCode = null;
        String errorMessage = null;
        try {
            patients = normalizer.normalize(request.format(), request.payload());
        } catch (InvalidPayloadException ex) {
            patients = List.of();
            errorCode = ex.code();
            errorMessage = ex.getMessage();
        }
        Instant completedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String status = errorCode == null ? "SUCCEEDED" : "FAILED";
        StoredResult result = new StoredResult(request.jobId(), request.eventId(), fingerprint,
                request.clientId(), request.correlationId(), status, patients.size(), errorCode, errorMessage,
                completedAt, UUID.randomUUID());

        // A concurrent event for the same job can win after the earlier lookup. ON CONFLICT waits
        // for its transaction, then we verify identity instead of overwriting its committed result.
        if (!repository.insertResult(result)) {
            ensureIdentical(repository.find(request.jobId()).orElseThrow(), request, fingerprint);
            return;
        }
        repository.insertPatients(request.jobId(), patients);
        NormalizationCompleted event = new NormalizationCompleted(1, result.completionEventId(), request.jobId(),
                request.clientId(), request.correlationId(), status, patients.size(), errorCode, errorMessage, completedAt);
        outbox.enqueue(event.eventId(), MessagingNames.RESULT_KEY, event);
    }

    @Transactional(readOnly = true)
    public ResultResponse result(UUID jobId, String clientId) {
        StoredResult result = repository.findOwned(jobId, clientId).orElseThrow(ResultNotFoundException::new);
        return new ResultResponse(result.jobId(), result.status(), result.recordCount(), result.errorCode(),
                result.errorMessage(), result.completedAt(), result.correlationId(), repository.patients(jobId));
    }

    private void ensureIdentical(StoredResult existing, IngestionRequested request, String fingerprint) {
        if (!existing.clientId().equals(request.clientId()) || !existing.requestHash().equals(fingerprint)) {
            throw new ConflictingRequestException();
        }
    }

    private void validateEnvelope(IngestionRequested request) {
        if (request == null || request.schemaVersion() != 1 || request.eventId() == null || request.jobId() == null
                || request.submittedAt() == null || request.clientId() == null
                || !request.clientId().matches("[A-Za-z0-9._-]{1,100}") || request.correlationId() == null
                || !request.correlationId().matches("[A-Za-z0-9._-]{1,80}") || request.format() == null
                || request.format().length() > 32 || request.payload() == null || request.payload().length() > 131_072) {
            throw new IllegalArgumentException("Invalid versioned ingestion event envelope.");
        }
    }

    private String fingerprint(IngestionRequested request) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            for (String value : List.of(request.jobId().toString(), request.clientId(), request.correlationId(),
                    request.format(), request.payload(), request.submittedAt().toString())) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                hash.update(bytes);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable.", ex);
        }
    }
}
