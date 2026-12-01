package com.ticket.order.messaging.kafka;

import com.ticket.events.Topics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration(proxyBeanMethods = false)
class KafkaTopicsConfiguration {

    private static final int PARTITIONS = 3;
    private static final int REPLICAS = 1;

    @Bean
    NewTopic inventoryCommandsTopic() {
        return topic(Topics.INVENTORY_COMMANDS);
    }

    @Bean
    NewTopic paymentCommandsTopic() {
        return topic(Topics.PAYMENT_COMMANDS);
    }

    @Bean
    NewTopic inventoryEventsTopic() {
        return topic(Topics.INVENTORY_EVENTS);
    }

    @Bean
    NewTopic inventoryEventsDeadLetterTopic() {
        return topic(DeadLetterTopics.of(Topics.INVENTORY_EVENTS));
    }

    @Bean
    NewTopic paymentEventsTopic() {
        return topic(Topics.PAYMENT_EVENTS);
    }

    @Bean
    NewTopic paymentEventsDeadLetterTopic() {
        return topic(DeadLetterTopics.of(Topics.PAYMENT_EVENTS));
    }

    private static NewTopic topic(String name) {
        return TopicBuilder.name(name).partitions(PARTITIONS).replicas(REPLICAS).build();
    }
}
