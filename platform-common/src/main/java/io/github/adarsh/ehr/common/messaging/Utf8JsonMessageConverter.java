package io.github.adarsh.ehr.common.messaging;

import java.nio.charset.StandardCharsets;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.MessageConversionException;
import org.springframework.amqp.support.converter.MessageConverter;

/** Explicit JSON strings only: no Java class names or polymorphic deserialization from messages. */
public final class Utf8JsonMessageConverter implements MessageConverter {
    @Override
    public Message toMessage(Object value, MessageProperties properties) {
        if (!(value instanceof String text)) throw new MessageConversionException("Expected JSON text");
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding(StandardCharsets.UTF_8.name());
        return new Message(text.getBytes(StandardCharsets.UTF_8), properties);
    }

    @Override
    public Object fromMessage(Message message) {
        if (message.getBody().length > 524_288) throw new MessageConversionException("Event exceeds size limit");
        return new String(message.getBody(), StandardCharsets.UTF_8);
    }
}
