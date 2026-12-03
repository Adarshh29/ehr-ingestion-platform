package io.github.adarsh.ehr.common.messaging;

import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OutboxPublisherTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final UUID id = UUID.randomUUID();
    private OutboxPublisher publisher;

    @BeforeEach void setup() throws Exception {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var rs = mock(ResultSet.class);
        when(rs.getObject("event_id", UUID.class)).thenReturn(id);
        when(rs.getString("routing_key")).thenReturn(MessagingNames.REQUEST_KEY);
        when(rs.getString("payload")).thenReturn("{\"schemaVersion\":1}");
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(invocation -> {
            RowMapper<?> mapper = invocation.getArgument(1);
            return List.of(mapper.mapRow(rs, 0));
        });
        publisher = new OutboxPublisher(jdbc, rabbit, transactions, 1);
    }

    @Test void confirmedRoutedMessageIsMarkedPublished() {
        brokerReply(true, false);
        publisher.publishPending();
        verify(jdbc).update(startsWith("UPDATE outbox SET published_at="), eq(id));
        verify(transactions).commit(any());
        verify(transactions, never()).rollback(any());
    }

    @Test void brokerNackKeepsEventPendingForRetry() {
        brokerReply(false, false);
        publisher.publishPending();
        verify(jdbc, never()).update(startsWith("UPDATE outbox SET published_at="), eq(id));
        verify(jdbc).update(contains("attempts=attempts+1"), any(), eq("PublishNotConfirmed"), eq(id));
        verify(transactions).commit(any());
    }

    @Test void unroutableMessageMustNotBeLostDespiteBrokerAck() {
        brokerReply(true, true);
        publisher.publishPending();
        verify(jdbc, never()).update(startsWith("UPDATE outbox SET published_at="), eq(id));
        verify(jdbc).update(contains("attempts=attempts+1"), any(), eq("PublishNotConfirmed"), eq(id));
    }

    @Test void databaseFailureAfterConfirmRollsBackSoReplayRemainsPossible() {
        brokerReply(true, false);
        doThrow(new IllegalStateException("test database failure")).when(jdbc)
                .update(startsWith("UPDATE outbox SET published_at="), eq(id));
        publisher.publishPending();
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
    }

    private void brokerReply(boolean ack, boolean returned) {
        doAnswer(invocation -> {
            Message message = invocation.getArgument(2);
            CorrelationData data = invocation.getArgument(3);
            assertThat(message.getMessageProperties().getMessageId()).isEqualTo(id.toString());
            if (returned) data.setReturned(new ReturnedMessage(message, 312, "NO_ROUTE", MessagingNames.EXCHANGE, MessagingNames.REQUEST_KEY));
            data.getFuture().complete(new CorrelationData.Confirm(ack, null));
            return null;
        }).when(rabbit).send(eq(MessagingNames.EXCHANGE), eq(MessagingNames.REQUEST_KEY), any(Message.class), any(CorrelationData.class));
    }
}
