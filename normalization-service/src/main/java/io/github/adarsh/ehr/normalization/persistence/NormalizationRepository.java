package io.github.adarsh.ehr.normalization.persistence;

import io.github.adarsh.ehr.common.contract.NormalizedPatient;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class NormalizationRepository {
    private static final RowMapper<StoredResult> RESULT_MAPPER = (rs, row) -> new StoredResult(
            rs.getObject("job_id", UUID.class), rs.getObject("request_event_id", UUID.class),
            rs.getString("request_hash"), rs.getString("client_id"), rs.getString("correlation_id"),
            rs.getString("status"), rs.getInt("record_count"), rs.getString("error_code"),
            rs.getString("error_message"), rs.getTimestamp("completed_at").toInstant(),
            rs.getObject("completion_event_id", UUID.class));
    private final JdbcTemplate jdbc;

    public NormalizationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean claimEvent(UUID eventId, UUID jobId, String requestHash) {
        return jdbc.update("""
                INSERT INTO request_receipts(event_id, job_id, request_hash) VALUES (?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, jobId, requestHash) == 1;
    }

    public Receipt receipt(UUID eventId) {
        return jdbc.queryForObject("SELECT job_id, request_hash FROM request_receipts WHERE event_id = ?",
                (rs, row) -> new Receipt(rs.getObject("job_id", UUID.class), rs.getString("request_hash")), eventId);
    }

    public Optional<StoredResult> find(UUID jobId) {
        return jdbc.query("SELECT * FROM normalization_results WHERE job_id = ?", RESULT_MAPPER, jobId)
                .stream().findFirst();
    }

    public Optional<StoredResult> findOwned(UUID jobId, String clientId) {
        return jdbc.query("SELECT * FROM normalization_results WHERE job_id = ? AND client_id = ?",
                RESULT_MAPPER, jobId, clientId).stream().findFirst();
    }

    public boolean insertResult(StoredResult result) {
        return jdbc.update("""
                INSERT INTO normalization_results(job_id, request_event_id, request_hash, client_id,
                    correlation_id, status, record_count, error_code, error_message, completed_at, completion_event_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (job_id) DO NOTHING
                """, result.jobId(), result.requestEventId(), result.requestHash(), result.clientId(),
                result.correlationId(), result.status(), result.recordCount(), result.errorCode(),
                result.errorMessage(), Timestamp.from(result.completedAt()), result.completionEventId()) == 1;
    }

    public void insertPatients(UUID jobId, List<NormalizedPatient> patients) {
        for (int i = 0; i < patients.size(); i++) {
            NormalizedPatient patient = patients.get(i);
            Date date = patient.birthDate() == null ? null : Date.valueOf(LocalDate.parse(patient.birthDate()));
            jdbc.update("""
                    INSERT INTO normalized_patients(job_id, ordinal, source_id, given_name, family_name, birth_date, gender)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, jobId, i, patient.sourceId(), patient.givenName(), patient.familyName(), date, patient.gender());
        }
    }

    public List<NormalizedPatient> patients(UUID jobId) {
        return jdbc.query("SELECT * FROM normalized_patients WHERE job_id = ? ORDER BY ordinal",
                (rs, row) -> new NormalizedPatient(rs.getString("source_id"), rs.getString("given_name"),
                        rs.getString("family_name"), rs.getDate("birth_date") == null ? null
                        : rs.getDate("birth_date").toLocalDate().toString(), rs.getString("gender")), jobId);
    }

    public record Receipt(UUID jobId, String requestHash) { }
}
