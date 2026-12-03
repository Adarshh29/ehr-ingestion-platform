package io.github.adarsh.ehr.intake.domain;

import io.github.adarsh.ehr.common.contract.NormalizationCompleted;
import io.github.adarsh.ehr.intake.api.JobResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JobRepository {
    private final JdbcTemplate jdbc;
    private static final RowMapper<StoredJob> MAPPER = (rs, row) -> new StoredJob(
            rs.getString("client_id"), rs.getString("request_fingerprint"),
            new JobResponse(rs.getObject("job_id", UUID.class), rs.getString("status"),
                    rs.getTimestamp("submitted_at").toInstant(), rs.getString("correlation_id"),
                    rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant(),
                    rs.getObject("record_count", Integer.class), rs.getString("error_code"), rs.getString("error_message")));

    public JobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean insert(UUID id, String client, String key, String fingerprint, String format, String correlation, Instant at) {
        return jdbc.update("""
                INSERT INTO ingestion_job(job_id,client_id,idempotency_key,request_fingerprint,format,correlation_id,submitted_at)
                VALUES (?,?,?,?,?,?,?) ON CONFLICT (client_id,idempotency_key) DO NOTHING
                """, id, client, key, fingerprint, format, correlation, Timestamp.from(at)) == 1;
    }

    StoredJob byKey(String client, String key) {
        return jdbc.query("SELECT * FROM ingestion_job WHERE client_id=? AND idempotency_key=?", MAPPER, client, key)
                .stream().findFirst().orElseThrow(() -> new IllegalStateException("Job insert did not resolve"));
    }

    Optional<StoredJob> owned(UUID id, String client) {
        return jdbc.query("SELECT * FROM ingestion_job WHERE job_id=? AND client_id=?", MAPPER, id, client).stream().findFirst();
    }

    StoredJob lock(UUID id) {
        return jdbc.query("SELECT * FROM ingestion_job WHERE job_id=? FOR UPDATE", MAPPER, id).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Completion references unknown job"));
    }

    Optional<String> completionFingerprint(UUID eventId) {
        return jdbc.query("SELECT event_fingerprint FROM consumed_completion WHERE event_id=?",
                (rs, n) -> rs.getString(1), eventId).stream().findFirst();
    }

    void recordCompletion(UUID eventId, UUID jobId, String fingerprint) {
        jdbc.update("INSERT INTO consumed_completion(event_id,job_id,event_fingerprint) VALUES (?,?,?)", eventId, jobId, fingerprint);
    }

    void complete(NormalizationCompleted event) {
        int changed = jdbc.update("""
                UPDATE ingestion_job SET status=?,completed_at=?,record_count=?,error_code=?,error_message=?
                WHERE job_id=? AND status='QUEUED'
                """, event.status(), Timestamp.from(event.completedAt()), event.recordCount(), event.errorCode(),
                event.errorMessage(), event.jobId());
        if (changed != 1) throw new IllegalStateException("Job completion transition failed");
    }
}
