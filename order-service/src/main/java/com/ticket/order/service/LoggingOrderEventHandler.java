package com.ticket.order.service;

import com.ticket.events.MessageEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class LoggingOrderEventHandler implements OrderEventHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingOrderEventHandler.class);

    @Override
    public void handle(MessageEnvelope<?> envelope) {
        LOGGER.info("Received {} {}", envelope.type(), envelope.messageId());
    }
}
