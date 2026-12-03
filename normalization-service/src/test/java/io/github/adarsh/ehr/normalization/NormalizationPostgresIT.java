package io.github.adarsh.ehr.normalization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.adarsh.ehr.common.contract.IngestionRequested;
import io.github.adarsh.ehr.common.contract.NormalizationCompleted;
import io.github.adarsh.ehr.normalization.service.ConflictingRequestException;
import io.github.adarsh.ehr.normalization.service.NormalizationService;
import io.github.adarsh.ehr.normalization.service.ResultNotFoundException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/** Real PostgreSQL tests. Docker is mandatory unless an explicit disposable external test DB is supplied. */
@SpringBootTest(properties = {
        "ehr.api-keys=demo-client:local-demo-key,other-client:local-other-key",
        "ehr.outbox.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.rabbitmq.dynamic=false",
        "spring.flyway.schemas=normalization_it",
        "spring.flyway.default-schema=normalization_it",
        "spring.datasource.hikari.schema=normalization_it"
})
class NormalizationPostgresIT {
    private static PostgreSQLContainer<?> postgres;
    private static final String PATIENT = """
            {"resourceType":"Patient","id":"synthetic-1","name":[{"family":"Example","given":["Alex"]}],
             "birthDate":"2000-02-29","gender":"other"}
            """;
    @Autowired NormalizationService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String externalUrl = System.getProperty("ehr.test.jdbc-url");
        if (externalUrl != null && !externalUrl.isBlank()) {
            registry.add("spring.datasource.url", () -> externalUrl);
            registry.add("spring.datasource.username", () -> System.getProperty("ehr.test.db-user", "postgres"));
            registry.add("spring.datasource.password", () -> System.getProperty("ehr.test.db-password", ""));
        } else {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start();
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", postgres::getUsername);
            registry.add("spring.datasource.password", postgres::getPassword);
        }
    }

    @BeforeEach
    void cleanDedicatedTestSchema() {
        jdbc.execute("TRUNCATE request_receipts, normalized_patients, normalization_results, outbox");
    }

    @Test
    void commitsResultPatientsAndCompletionTogether() throws Exception {
        IngestionRequested request = request(PATIENT);
        service.process(request);
        var result = service.result(request.jobId(), request.clientId());
        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.recordCount()).isEqualTo(1);
        assertThat(result.records()).hasSize(1);
        assertThat(result.records().getFirst().birthDate()).isEqualTo("2000-02-29");
        String json = jdbc.queryForObject("SELECT payload FROM outbox", String.class);
        NormalizationCompleted completion = mapper.readValue(json, NormalizationCompleted.class);
        assertThat(completion.jobId()).isEqualTo(request.jobId());
        assertThat(completion.clientId()).isEqualTo(request.clientId());
        assertThat(completion.recordCount()).isEqualTo(result.recordCount());
        assertThat(count("request_receipts")).isEqualTo(1);
    }

    @Test
    void concurrentDuplicateDeliveryHasOneSetOfEffects() throws Exception {
        IngestionRequested request = request(PATIENT);
        concurrently(24, index -> request);
        assertThat(count("request_receipts")).isEqualTo(1);
        assertThat(count("normalization_results")).isEqualTo(1);
        assertThat(count("normalized_patients")).isEqualTo(1);
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void concurrentNewEventIdsForSameJobStillHaveOneResultAndStableCompletion() throws Exception {
        IngestionRequested request = request(PATIENT);
        concurrently(24, index -> withEvent(request, UUID.randomUUID()));
        UUID completion = jdbc.queryForObject("SELECT completion_event_id FROM normalization_results", UUID.class);
        service.process(withEvent(request, UUID.randomUUID()));
        assertThat(count("request_receipts")).isEqualTo(25);
        assertThat(count("normalization_results")).isEqualTo(1);
        assertThat(count("normalized_patients")).isEqualTo(1);
        assertThat(count("outbox")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT event_id FROM outbox", UUID.class)).isEqualTo(completion);
    }

    @Test
    void partialBundleDomainFailureProducesNoPatientRows() {
        String bundle = "{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[{\"resource\":" + PATIENT
                + "},{\"resource\":{\"resourceType\":\"Patient\",\"id\":\"invalid-patient\"}}]}";
        IngestionRequested request = request(bundle);
        service.process(request);
        var result = service.result(request.jobId(), request.clientId());
        assertThat(result.status()).isEqualTo("FAILED");
        assertThat(result.recordCount()).isZero();
        assertThat(result.records()).isEmpty();
        assertThat(result.errorCode()).isEqualTo("INVALID_PATIENT");
        assertThat(count("normalized_patients")).isZero();
        assertThat(count("outbox")).isEqualTo(1);
        service.process(request);
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void outboxFailureRollsBackRowsAndReceiptSoRedeliveryCanRecover() {
        jdbc.execute("""
                CREATE FUNCTION normalization_it.fail_outbox_insert() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'synthetic injected outbox failure'; END;
                $$
                """);
        jdbc.execute("CREATE TRIGGER fail_outbox BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION normalization_it.fail_outbox_insert()");
        IngestionRequested request = request(PATIENT);
        try {
            assertThatThrownBy(() -> service.process(request)).isInstanceOf(RuntimeException.class);
            assertThat(count("request_receipts")).isZero();
            assertThat(count("normalization_results")).isZero();
            assertThat(count("normalized_patients")).isZero();
            assertThat(count("outbox")).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER fail_outbox ON outbox");
            jdbc.execute("DROP FUNCTION normalization_it.fail_outbox_insert()");
        }
        service.process(request);
        assertThat(service.result(request.jobId(), request.clientId()).status()).isEqualTo("SUCCEEDED");
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void reusedEventOrJobWithDifferentContentCannotOverwriteResult() {
        IngestionRequested request = request(PATIENT);
        service.process(request);
        IngestionRequested changed = new IngestionRequested(1, request.eventId(), request.jobId(), request.clientId(),
                request.correlationId(), request.format(), PATIENT.replace("Alex", "Altered"), request.submittedAt());
        assertThatThrownBy(() -> service.process(changed)).isInstanceOf(ConflictingRequestException.class);
        assertThatThrownBy(() -> service.process(withEvent(changed, UUID.randomUUID())))
                .isInstanceOf(ConflictingRequestException.class);
        assertThat(service.result(request.jobId(), request.clientId()).records().getFirst().givenName()).isEqualTo("Alex");
        assertThat(count("request_receipts")).isEqualTo(1);
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void resultCannotBeReadByAnotherClient() {
        IngestionRequested request = request(PATIENT);
        service.process(request);
        assertThatThrownBy(() -> service.result(request.jobId(), "other-client")).isInstanceOf(ResultNotFoundException.class);
        assertThatThrownBy(() -> service.result(UUID.randomUUID(), request.clientId())).isInstanceOf(ResultNotFoundException.class);
    }

    @Test
    void unsupportedEnvelopeVersionHasNoDatabaseEffects() {
        IngestionRequested request = request(PATIENT);
        var unsupported = new IngestionRequested(99, request.eventId(), request.jobId(), request.clientId(),
                request.correlationId(), request.format(), request.payload(), request.submittedAt());
        assertThatThrownBy(() -> service.process(unsupported)).isInstanceOf(IllegalArgumentException.class);
        assertThat(count("request_receipts")).isZero();
        assertThat(count("outbox")).isZero();
    }

    private void concurrently(int attempts, java.util.function.IntFunction<IngestionRequested> requests) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                IngestionRequested request = requests.apply(i);
                futures.add(executor.submit(() -> {
                    start.await();
                    service.process(request);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }
    }

    private int count(String table) {
        // Table names are fixed test literals, never caller input.
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private IngestionRequested request(String payload) {
        return new IngestionRequested(1, UUID.randomUUID(), UUID.randomUUID(), "demo-client", "test-correlation",
                "FHIR_JSON", payload, Instant.parse("2026-12-03T00:00:00Z"));
    }

    private IngestionRequested withEvent(IngestionRequested request, UUID eventId) {
        return new IngestionRequested(request.schemaVersion(), eventId, request.jobId(), request.clientId(),
                request.correlationId(), request.format(), request.payload(), request.submittedAt());
    }
}
