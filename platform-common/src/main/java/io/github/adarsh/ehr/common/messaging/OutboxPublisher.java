package io.github.adarsh.ehr.common.messaging;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** At-least-once publishing. A crash after confirm/before commit intentionally permits redelivery. */
public class OutboxPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxPublisher.class);
    private final JdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final TransactionTemplate transaction;
    private final int batchSize;

    public OutboxPublisher(JdbcTemplate jdbc, RabbitTemplate rabbit, PlatformTransactionManager manager, int batchSize) {
        if (batchSize < 1 || batchSize > 1000) throw new IllegalArgumentException("Invalid outbox batch size");
        this.jdbc = jdbc; this.rabbit = rabbit; this.transaction = new TransactionTemplate(manager); this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${ehr.outbox.poll-delay-ms:500}")
    public void publishPending() {
        try {
            for (int i = 0; i < batchSize; i++) {
                if (!Boolean.TRUE.equals(transaction.execute(ignored -> publishOne()))) break;
            }
        } catch (RuntimeException failure) {
            // Only the type is safe to log: driver/broker exception messages can contain connection details.
            LOG.warn("Outbox poll deferred; cause={}", failure.getClass().getSimpleName());
        }
    }

    private boolean publishOne() {
        var rows = jdbc.query("""
                SELECT event_id, routing_key, payload, attempts FROM outbox
                WHERE published_at IS NULL AND next_attempt_at <= CURRENT_TIMESTAMP
                ORDER BY next_attempt_at, created_at LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs, n) -> new Pending(rs.getObject("event_id", UUID.class), rs.getString("routing_key"),
                rs.getString("payload"), rs.getInt("attempts")));
        if (rows.isEmpty()) return false;
        var row = rows.getFirst();
        try {
            var properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setContentEncoding(StandardCharsets.UTF_8.name());
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setMessageId(row.id().toString());
            var correlation = new CorrelationData(UUID.randomUUID().toString());
            rabbit.send(MessagingNames.EXCHANGE, row.key(),
                    new Message(row.payload().getBytes(StandardCharsets.UTF_8), properties), correlation);
            var confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (!confirm.isAck() || correlation.getReturned() != null) throw new PublishNotConfirmed();
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            jdbc.update("""
                    UPDATE outbox SET attempts=attempts+1, next_attempt_at=?, last_error=? WHERE event_id=?
                    """, Timestamp.from(Instant.now().plusSeconds(retryDelaySeconds(row.attempts()))),
                    failure.getClass().getSimpleName(), row.id());
            LOG.warn("Outbox publish deferred; eventId={} cause={}", row.id(), failure.getClass().getSimpleName());
            return false;
        }
        jdbc.update("UPDATE outbox SET published_at=CURRENT_TIMESTAMP, last_error=NULL WHERE event_id=?", row.id());
        return true;
    }

    static long retryDelaySeconds(int priorAttempts) { return Math.min(60, 1L << Math.min(Math.max(priorAttempts, 0), 6)); }
    private record Pending(UUID id, String key, String payload, int attempts) {}
    private static final class PublishNotConfirmed extends RuntimeException {}
}
