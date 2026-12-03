package io.github.adarsh.ehr.intake.domain;

import io.github.adarsh.ehr.common.contract.IngestionRequested;
import io.github.adarsh.ehr.common.messaging.MessagingNames;
import io.github.adarsh.ehr.common.messaging.OutboxStore;
import io.github.adarsh.ehr.intake.api.JobResponse;
import io.github.adarsh.ehr.intake.api.SubmissionRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
public class IntakeService {
    private final JobRepository jobs;
    private final OutboxStore outbox;

    public IntakeService(JobRepository jobs, OutboxStore outbox) {
        this.jobs = jobs;
        this.outbox = outbox;
    }

    @Transactional
    public JobResponse submit(String client, String key, String correlation, SubmissionRequest request) {
        String fingerprint = RequestFingerprint.of(request.format(), request.payload());
        UUID id = UUID.randomUUID();
        Instant submittedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        boolean inserted = jobs.insert(id, client, key, fingerprint, request.format(), correlation, submittedAt);
        // READ COMMITTED's next statement sees the winning concurrent transaction after ON CONFLICT waits.
        StoredJob stored = jobs.byKey(client, key);
        if (!stored.fingerprint().equals(fingerprint)) throw new IdempotencyConflictException();
        if (inserted) {
            UUID eventId = UUID.randomUUID();
            outbox.enqueue(eventId, MessagingNames.REQUEST_KEY,
                    new IngestionRequested(1, eventId, id, client, correlation, request.format(), request.payload(), submittedAt));
        }
        return stored.response();
    }

    @Transactional(readOnly = true)
    public JobResponse status(String client, UUID jobId) {
        return jobs.owned(jobId, client).orElseThrow(JobNotFoundException::new).response();
    }
}
