package io.github.adarsh.ehr.common.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public class OutboxStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public OutboxStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void enqueue(UUID eventId, String routingKey, Object event) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox enqueue requires the caller's database transaction");
        }
        try {
            jdbc.update("INSERT INTO outbox(event_id, routing_key, payload) VALUES (?, ?, ?)",
                    eventId, routingKey, mapper.writeValueAsString(event));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Event cannot be serialized", e);
        }
    }
}
