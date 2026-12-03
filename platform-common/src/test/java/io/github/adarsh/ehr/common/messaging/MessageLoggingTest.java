package io.github.adarsh.ehr.common.messaging;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import static org.assertj.core.api.Assertions.assertThat;

class MessageLoggingTest {
    @Test void frameworkMessageRepresentationDoesNotPrintShortJsonPayloads() {
        new MessagingConfiguration();
        var properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        var message = new Message("{\"name\":\"SyntheticExample\"}".getBytes(StandardCharsets.UTF_8), properties);
        assertThat(message.toString()).doesNotContain("SyntheticExample");
    }
}
