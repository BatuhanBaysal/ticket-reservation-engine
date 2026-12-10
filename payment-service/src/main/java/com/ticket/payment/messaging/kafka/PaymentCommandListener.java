package com.ticket.payment.messaging.kafka;

import com.ticket.events.InvalidMessageException;
import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.Topics;
import com.ticket.payment.service.InboxProcessor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
public class PaymentCommandListener {

    static final String GROUP = "payment-service";

    private static final String CORRELATION_ID = "correlationId";
    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentCommandListener.class);

    private final MessageCodec codec;
    private final InboxProcessor processor;

    public PaymentCommandListener(MessageCodec codec, InboxProcessor processor) {
        this.codec = codec;
        this.processor = processor;
    }

    @KafkaListener(
        id = "payment-commands",
        topics = Topics.PAYMENT_COMMANDS,
        groupId = GROUP,
        autoStartup = "${payment.consumer.enabled:true}")
    public void onCommand(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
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
