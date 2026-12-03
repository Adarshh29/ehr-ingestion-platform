package io.github.adarsh.ehr.intake.domain;

import io.github.adarsh.ehr.common.contract.NormalizationCompleted;
import io.github.adarsh.ehr.intake.IntakeApplication;
import io.github.adarsh.ehr.intake.api.JobResponse;
import io.github.adarsh.ehr.intake.api.SubmissionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(classes = IntakeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "ehr.api-keys=alice:alice-test-api-key", "ehr.outbox.enabled=false", "spring.rabbitmq.dynamic=false",
        "spring.rabbitmq.listener.simple.auto-startup=false", "spring.flyway.schemas=intake_it", "spring.flyway.default-schema=intake_it"})
class IntakePostgresIT {
    private static PostgreSQLContainer<?> postgres;
    @Autowired IntakeService intake;
    @Autowired CompletionService completions;
    @Autowired JdbcTemplate jdbc;
    private static final SubmissionRequest REQUEST = new SubmissionRequest("FHIR_JSON", "{\"resourceType\":\"Patient\",\"id\":\"synthetic-1\"}");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String external = System.getProperty("ehr.test.jdbc-url");
        String url, user, password;
        if (external != null && !external.isBlank()) {
            url = external;
            user = System.getProperty("ehr.test.db-user", "postgres");
            password = System.getProperty("ehr.test.db-password", "postgres");
        } else {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start(); // Missing Docker is a visible integration failure, never a skipped test.
            url = postgres.getJdbcUrl(); user = postgres.getUsername(); password = postgres.getPassword();
        }
        final String configuredUrl = url + (url.contains("?") ? "&" : "?") + "currentSchema=intake_it";
        final String configuredUser = user, configuredPassword = password;
        registry.add("spring.datasource.url", () -> configuredUrl);
        registry.add("spring.datasource.username", () -> configuredUser);
        registry.add("spring.datasource.password", () -> configuredPassword);
    }

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("TRUNCATE consumed_completion, outbox, ingestion_job");
    }

    @Test
    void concurrentExactRetriesCreateOneDurableJobAndOneOutboxEvent() throws Exception {
        int concurrency = 16;
        var pool = Executors.newFixedThreadPool(concurrency);
        try {
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<JobResponse>>();
            for (int n = 0; n < concurrency; n++) {
                final int index = n;
                results.add(pool.submit(() -> { start.await(); return intake.submit("alice", "concurrent-key", "corr-" + index, REQUEST); }));
            }
            start.countDown();
            var ids = new java.util.HashSet<UUID>();
            var correlations = new java.util.HashSet<String>();
            for (var result : results) {
                JobResponse job = result.get(30, TimeUnit.SECONDS);
                ids.add(job.jobId()); correlations.add(job.correlationId());
            }
            assertThat(ids).hasSize(1);
            assertThat(correlations).hasSize(1);
            assertThat(count("ingestion_job")).isEqualTo(1);
            assertThat(count("outbox")).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void conflictingRetryDoesNotChangeOriginalJobOrPublishAgain() {
        JobResponse original = submit();
        assertThatThrownBy(() -> intake.submit("alice", "key", "new-correlation", new SubmissionRequest("FHIR_JSON", "different")))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(intake.status("alice", original.jobId())).isEqualTo(original);
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void failedOutboxWriteRollsBackJobAndAllowsRetry() {
        jdbc.execute("CREATE FUNCTION intake_it.reject_outbox() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'injected outbox failure'; END; $$");
        jdbc.execute("CREATE TRIGGER injected_failure BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION intake_it.reject_outbox()");
        try {
            assertThatThrownBy(this::submit).isInstanceOf(DataAccessException.class);
            assertThat(count("ingestion_job")).isZero();
            assertThat(count("outbox")).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER injected_failure ON outbox");
            jdbc.execute("DROP FUNCTION intake_it.reject_outbox()");
        }
        assertThat(submit().status()).isEqualTo("QUEUED");
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void ownerScopesStatusAndIdempotencyKeys() {
        JobResponse alice = submit();
        assertThatThrownBy(() -> intake.status("bob", alice.jobId())).isInstanceOf(JobNotFoundException.class);
        JobResponse bob = intake.submit("bob", "key", "bob-correlation", REQUEST);
        assertThat(bob.jobId()).isNotEqualTo(alice.jobId());
        assertThat(count("ingestion_job")).isEqualTo(2);
    }

    @Test
    void completionDuplicatesAreHarmlessAndTerminalOutcomeCannotBeOverwritten() {
        JobResponse job = submit();
        var completion = success(job);
        completions.accept(completion);
        completions.accept(completion);
        assertThat(count("consumed_completion")).isEqualTo(1);
        assertThat(intake.status("alice", job.jobId()).status()).isEqualTo("SUCCEEDED");
        var conflicting = new NormalizationCompleted(1, UUID.randomUUID(), job.jobId(), "alice", "correlation",
                "FAILED", 0, "INVALID_PAYLOAD", "Invalid synthetic payload.", completion.completedAt());
        assertThatThrownBy(() -> completions.accept(conflicting)).isInstanceOf(IllegalArgumentException.class);
        assertThat(count("consumed_completion")).isEqualTo(1);
        assertThat(intake.status("alice", job.jobId()).status()).isEqualTo("SUCCEEDED");
    }

    @Test
    void completionWithWrongOwnerDoesNotChangeJob() {
        JobResponse job = submit();
        var invalid = new NormalizationCompleted(1, UUID.randomUUID(), job.jobId(), "bob", "correlation",
                "SUCCEEDED", 1, null, null, Instant.now());
        assertThatThrownBy(() -> completions.accept(invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThat(intake.status("alice", job.jobId()).status()).isEqualTo("QUEUED");
        assertThat(count("consumed_completion")).isZero();
    }

    @Test
    void reusedCompletionEventIdWithDifferentContentIsRejected() {
        JobResponse job = submit();
        var completion = success(job);
        completions.accept(completion);
        var changed = new NormalizationCompleted(1, completion.eventId(), job.jobId(), "alice", "correlation",
                "SUCCEEDED", 2, null, null, completion.completedAt());
        assertThatThrownBy(() -> completions.accept(changed)).isInstanceOf(IllegalArgumentException.class);
        assertThat(intake.status("alice", job.jobId()).recordCount()).isEqualTo(1);
    }

    private JobResponse submit() { return intake.submit("alice", "key", "correlation", REQUEST); }
    private NormalizationCompleted success(JobResponse job) {
        return new NormalizationCompleted(1, UUID.randomUUID(), job.jobId(), "alice", "correlation", "SUCCEEDED", 1,
                null, null, Instant.parse("2026-01-02T12:00:00.123456Z"));
    }
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }
}
