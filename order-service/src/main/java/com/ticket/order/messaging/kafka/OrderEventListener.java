package com.ticket.order.messaging.kafka;

import com.ticket.events.InvalidMessageException;
import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.Topics;
import com.ticket.order.service.InboxProcessor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
public class OrderEventListener {

    static final String GROUP = "order-service";

    private static final String CORRELATION_ID = "correlationId";
    private static final Logger LOGGER = LoggerFactory.getLogger(OrderEventListener.class);

    private final MessageCodec codec;
    private final InboxProcessor processor;

    public OrderEventListener(MessageCodec codec, InboxProcessor processor) {
        this.codec = codec;
        this.processor = processor;
    }

    @KafkaListener(
        id = "order-inventory-events",
        topics = Topics.INVENTORY_EVENTS,
        groupId = GROUP,
        autoStartup = "${order.consumer.enabled:true}")
    public void onInventoryEvent(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        consume(record, acknowledgment);
    }

    @KafkaListener(
        id = "order-payment-events",
        topics = Topics.PAYMENT_EVENTS,
        groupId = GROUP,
        autoStartup = "${order.consumer.enabled:true}")
    public void onPaymentEvent(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        consume(record, acknowledgment);
    }

    private void consume(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        if (record.value() == null) {
            throw new InvalidMessageException("The record has no value");
        }
        MessageEnvelope<?> envelope = codec.fromJson(record.value());
        MDC.put(CORRELATION_ID, envelope.correlationId());
        try {
            boolean handled = processor.process(envelope);
            LOGGER.info("{} {} {} from partition {} at offset {}",
                handled ? "Handled" : "Skipped the repeated", envelope.type(), envelope.messageId(),
                record.partition(), record.offset());
            acknowledgment.acknowledge();
        } finally {
            MDC.remove(CORRELATION_ID);
        }
    }
}
