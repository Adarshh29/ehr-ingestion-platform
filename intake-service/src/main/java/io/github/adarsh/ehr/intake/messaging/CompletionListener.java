package io.github.adarsh.ehr.intake.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.adarsh.ehr.common.contract.NormalizationCompleted;
import io.github.adarsh.ehr.common.messaging.MessagingNames;
import io.github.adarsh.ehr.intake.domain.CompletionService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class CompletionListener {
    private final CompletionService service;
    private final ObjectMapper mapper;

    public CompletionListener(CompletionService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @RabbitListener(queues = MessagingNames.RESULT_QUEUE)
    public void receive(String json) {
        try {
            service.accept(mapper.readValue(json, NormalizationCompleted.class));
        } catch (JsonProcessingException e) {
            // Keep raw payloads out of exception chains and operational logs.
            throw new IllegalArgumentException("Malformed completion JSON");
        }
    }
}
