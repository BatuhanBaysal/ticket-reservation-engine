package com.ticket.payment.service;

import com.ticket.events.MessageEnvelope;

public interface PaymentCommandHandler {

    void handle(MessageEnvelope<?> envelope);
}
