package com.ticket.payment.service;

import com.ticket.events.MessageEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class LoggingPaymentCommandHandler implements PaymentCommandHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingPaymentCommandHandler.class);

    @Override
    public void handle(MessageEnvelope<?> envelope) {
        LOGGER.info("Received {} {}", envelope.type(), envelope.messageId());
    }
}
