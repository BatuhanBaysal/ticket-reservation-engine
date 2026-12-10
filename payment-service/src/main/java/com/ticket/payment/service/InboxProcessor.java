package com.ticket.payment.service;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.Require;
import com.ticket.payment.messaging.inbox.InboxGuard;
import org.springframework.stereotype.Service;

@Service
public class InboxProcessor {

    static final String CONSUMER = "payment-service";

    private final InboxGuard inbox;
    private final TransactionAttempts attempts;
    private final PaymentCommandHandler handler;

    public InboxProcessor(InboxGuard inbox, TransactionAttempts attempts, PaymentCommandHandler handler) {
        this.inbox = inbox;
        this.attempts = attempts;
        this.handler = handler;
    }

    public boolean process(MessageEnvelope<?> envelope) {
        Require.notNull(envelope, "envelope");
        return attempts.run(() -> processOnce(envelope));
    }

    private boolean processOnce(MessageEnvelope<?> envelope) {
        if (!inbox.firstDelivery(envelope.messageId(), CONSUMER)) {
            return false;
        }
        handler.handle(envelope);
        return true;
    }
}
