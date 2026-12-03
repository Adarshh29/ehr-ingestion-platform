package io.github.adarsh.ehr.common.messaging;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real PostgreSQL locking and rollback, with deterministic broker confirmations injected at the boundary. */
class OutboxPublisherPostgresIT {
    private static PostgreSQLContainer<?> postgres;
    private static PGSimpleDataSource dataSource;
    private static JdbcTemplate jdbc;
    private RabbitTemplate rabbit;
    private OutboxPublisher publisher;

    @BeforeAll
    static void database() {
        String url = System.getProperty("ehr.test.jdbc-url");
        String user, password;
        if (url != null && !url.isBlank()) {
            user = System.getProperty("ehr.test.db-user", "postgres");
            password = System.getProperty("ehr.test.db-password", "postgres");
        } else {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start(); // No Docker means an explicit integration-test failure.
            url = postgres.getJdbcUrl();
            user = postgres.getUsername();
            password = postgres.getPassword();
        }
        var bootstrap = new PGSimpleDataSource();
        bootstrap.setURL(url);
        bootstrap.setUser(user);
        bootstrap.setPassword(password);
        new JdbcTemplate(bootstrap).execute("CREATE SCHEMA IF NOT EXISTS common_it");

        dataSource = new PGSimpleDataSource();
        dataSource.setURL(url + (url.contains("?") ? "&" : "?") + "currentSchema=common_it");
        dataSource.setUser(user);
        dataSource.setPassword(password);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS outbox (
                    event_id UUID PRIMARY KEY,
                    routing_key VARCHAR(100) NOT NULL,
                    payload TEXT NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    published_at TIMESTAMPTZ,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    last_error VARCHAR(255)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS outbox_pending_idx ON outbox(next_attempt_at, created_at) WHERE published_at IS NULL");
    }

    @AfterAll
    static void stopContainer() {
        if (postgres != null) postgres.stop();
    }

    @BeforeEach
    void setup() {
        jdbc.execute("TRUNCATE outbox");
        rabbit = mock(RabbitTemplate.class);
        publisher = new OutboxPublisher(jdbc, rabbit, new DataSourceTransactionManager(dataSource), 10);
    }

    @Test
    void acknowledgementCommitsPublishedTimestampAndDoesNotResend() {
        UUID id = enqueue();
        respond(rabbit, false);

        publisher.publishPending();
        publisher.publishPending();

        assertThat(publishedAt(id)).isNotNull();
        assertThat(attempts(id)).isZero();
        verify(rabbit, times(1)).send(eq(MessagingNames.EXCHANGE), eq(MessagingNames.REQUEST_KEY),
                any(Message.class), any(CorrelationData.class));
    }

    @Test
    void acknowledgementWithMandatoryReturnKeepsRealRowPending() {
        UUID id = enqueue();
        respond(rabbit, true);

        publisher.publishPending();

        assertThat(publishedAt(id)).isNull();
        assertThat(attempts(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox WHERE event_id=?", String.class, id))
                .isEqualTo("PublishNotConfirmed");
        assertThat(jdbc.queryForObject("SELECT next_attempt_at > created_at FROM outbox WHERE event_id=?", Boolean.class, id))
                .isTrue();
    }

    @Test
    void databaseFailureAfterBrokerAckRollsBackAndReplayRepublishes() {
        UUID id = enqueue();
        respond(rabbit, false);
        jdbc.execute("""
                CREATE FUNCTION common_it.reject_publish_update() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.published_at IS NOT NULL THEN RAISE EXCEPTION 'injected publication update failure'; END IF;
                    RETURN NEW;
                END;
                $$
                """);
        try {
            jdbc.execute("CREATE TRIGGER injected_publication_failure BEFORE UPDATE ON outbox FOR EACH ROW EXECUTE FUNCTION common_it.reject_publish_update()");
            try {
                publisher.publishPending();
                assertThat(publishedAt(id)).isNull();
                assertThat(attempts(id)).isZero();
                verify(rabbit, times(1)).send(eq(MessagingNames.EXCHANGE), eq(MessagingNames.REQUEST_KEY),
                        any(Message.class), any(CorrelationData.class));
            } finally {
                jdbc.execute("DROP TRIGGER IF EXISTS injected_publication_failure ON outbox");
            }
        } finally {
            jdbc.execute("DROP FUNCTION IF EXISTS common_it.reject_publish_update()");
        }

        publisher.publishPending();
        assertThat(publishedAt(id)).isNotNull();
        // The same durable event is deliberately resent: consumers must tolerate this crash window.
        verify(rabbit, times(2)).send(eq(MessagingNames.EXCHANGE), eq(MessagingNames.REQUEST_KEY),
                argThat(message -> id.toString().equals(message.getMessageProperties().getMessageId())), any(CorrelationData.class));
    }

    @Test
    void competingPublisherSkipsLockedRowInsteadOfPublishingItTwice() throws Exception {
        UUID id = enqueue();
        var firstHasLock = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstHasLock.countDown();
            if (!releaseFirst.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release first publisher");
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(eq(MessagingNames.EXCHANGE), eq(MessagingNames.REQUEST_KEY), any(Message.class), any(CorrelationData.class));
        var secondRabbit = mock(RabbitTemplate.class);
        respond(secondRabbit, false);
        var secondPublisher = new OutboxPublisher(jdbc, secondRabbit, new DataSourceTransactionManager(dataSource), 10);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(publisher::publishPending);
            try {
                assertThat(firstHasLock.await(5, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(secondPublisher::publishPending);
                // A SELECT without SKIP LOCKED would wait for the unreleased first transaction here.
                second.get(5, TimeUnit.SECONDS);
                verifyNoInteractions(secondRabbit);
                assertThat(publishedAt(id)).isNull();
            } finally {
                releaseFirst.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            assertThat(publishedAt(id)).isNotNull();
            secondPublisher.publishPending();
            verifyNoInteractions(secondRabbit);
            verify(rabbit, times(1)).send(eq(MessagingNames.EXCHANGE), eq(MessagingNames.REQUEST_KEY),
                    any(Message.class), any(CorrelationData.class));
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static void respond(RabbitTemplate template, boolean returned) {
        doAnswer(invocation -> {
            Message message = invocation.getArgument(2);
            CorrelationData correlation = invocation.getArgument(3);
            if (returned) correlation.setReturned(new ReturnedMessage(message, 312, "NO_ROUTE", MessagingNames.EXCHANGE, MessagingNames.REQUEST_KEY));
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(template).send(eq(MessagingNames.EXCHANGE), eq(MessagingNames.REQUEST_KEY), any(Message.class), any(CorrelationData.class));
    }

    private static UUID enqueue() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO outbox(event_id,routing_key,payload) VALUES (?,?,?)", id, MessagingNames.REQUEST_KEY,
                "{\"schemaVersion\":1,\"synthetic\":true}");
        return id;
    }

    private static Timestamp publishedAt(UUID id) {
        return jdbc.queryForObject("SELECT published_at FROM outbox WHERE event_id=?", Timestamp.class, id);
    }

    private static int attempts(UUID id) {
        return jdbc.queryForObject("SELECT attempts FROM outbox WHERE event_id=?", Integer.class, id);
    }
}
