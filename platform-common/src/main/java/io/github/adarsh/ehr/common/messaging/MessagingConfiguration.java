package io.github.adarsh.ehr.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class MessagingConfiguration {
    static {
        // Framework shutdown/error paths can call Message.toString outside our listener handler.
        Message.setMaxBodyLength(0);
    }
    @Bean
    public Declarables eventTopology() {
        DirectExchange events = new DirectExchange(MessagingNames.EXCHANGE, true, false);
        DirectExchange dead = new DirectExchange(MessagingNames.DEAD_EXCHANGE, true, false);
        Queue requests = QueueBuilder.durable(MessagingNames.REQUEST_QUEUE)
                .deadLetterExchange(MessagingNames.DEAD_EXCHANGE).deadLetterRoutingKey(MessagingNames.REQUEST_KEY).build();
        Queue results = QueueBuilder.durable(MessagingNames.RESULT_QUEUE)
                .deadLetterExchange(MessagingNames.DEAD_EXCHANGE).deadLetterRoutingKey(MessagingNames.RESULT_KEY).build();
        Queue deadRequests = QueueBuilder.durable(MessagingNames.REQUEST_QUEUE + ".dead").build();
        Queue deadResults = QueueBuilder.durable(MessagingNames.RESULT_QUEUE + ".dead").build();
        return new Declarables(events, dead, requests, results, deadRequests, deadResults,
                BindingBuilder.bind(requests).to(events).with(MessagingNames.REQUEST_KEY),
                BindingBuilder.bind(results).to(events).with(MessagingNames.RESULT_KEY),
                BindingBuilder.bind(deadRequests).to(dead).with(MessagingNames.REQUEST_KEY),
                BindingBuilder.bind(deadResults).to(dead).with(MessagingNames.RESULT_KEY));
    }

    @Bean
    public Utf8JsonMessageConverter messageConverter() { return new Utf8JsonMessageConverter(); }

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer, ConnectionFactory connectionFactory,
            Utf8JsonMessageConverter converter) {
        var factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setMessageConverter(converter);
        factory.setAcknowledgeMode(AcknowledgeMode.AUTO);
        factory.setDefaultRequeueRejected(false);
        factory.setErrorHandler(failure -> LoggerFactory.getLogger(MessagingConfiguration.class)
                .warn("Listener delivery rejected; cause={}", failure.getClass().getSimpleName()));
        factory.setAdviceChain(RetryInterceptorBuilder.stateless().maxAttempts(3)
                .backOffOptions(500, 2, 2000).recoverer((message, cause) -> {
                    // Default recoverers can log the failed message body. Never log healthcare payloads.
                    throw new AmqpRejectAndDontRequeueException("Delivery rejected after bounded retries", false, null);
                }).build());
        return factory;
    }

    @Bean
    public OutboxStore outboxStore(JdbcTemplate jdbc, ObjectMapper mapper) { return new OutboxStore(jdbc, mapper); }

    @Bean
    @ConditionalOnProperty(name = "ehr.outbox.enabled", havingValue = "true", matchIfMissing = true)
    public OutboxPublisher outboxPublisher(JdbcTemplate jdbc, RabbitTemplate rabbit,
            PlatformTransactionManager manager, @Value("${ehr.outbox.batch-size:50}") int batchSize) {
        rabbit.setMandatory(true);
        return new OutboxPublisher(jdbc, rabbit, manager, batchSize);
    }
}
