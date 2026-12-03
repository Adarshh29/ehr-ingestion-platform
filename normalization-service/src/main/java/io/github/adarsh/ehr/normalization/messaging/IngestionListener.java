package io.github.adarsh.ehr.normalization.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.adarsh.ehr.common.contract.IngestionRequested;
import io.github.adarsh.ehr.common.messaging.MessagingNames;
import io.github.adarsh.ehr.normalization.service.NormalizationService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class IngestionListener {
    private final ObjectMapper mapper;
    private final NormalizationService service;

    public IngestionListener(ObjectMapper mapper, NormalizationService service) {
        this.mapper = mapper;
        this.service = service;
    }

    @RabbitListener(queues = MessagingNames.REQUEST_QUEUE)
    public void receive(String json) {
        if (json == null || json.length() > 800_000) {
            throw new IllegalArgumentException("Ingestion event exceeds the supported envelope size.");
        }
        IngestionRequested event;
        try {
            event = mapper.readValue(json, IngestionRequested.class);
        } catch (JsonProcessingException ex) {
            // Do not attach Jackson's exception: its message can echo sensitive input in listener logs.
            throw new IllegalArgumentException("Malformed ingestion event envelope.");
        }
        service.process(event);
    }
}
