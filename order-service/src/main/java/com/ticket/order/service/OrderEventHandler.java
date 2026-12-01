package com.ticket.order.service;

import com.ticket.events.MessageEnvelope;

public interface OrderEventHandler {

    void handle(MessageEnvelope<?> envelope);
}
