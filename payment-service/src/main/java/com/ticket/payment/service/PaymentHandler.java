package com.ticket.payment.service;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Require;
import com.ticket.events.Topics;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.domain.Payment;
import com.ticket.payment.messaging.outbox.OutboxWriter;
import com.ticket.payment.repository.PaymentRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class PaymentHandler implements PaymentCommandHandler {

    static final String CARD_DECLINED = "CARD_DECLINED";
    static final String REQUEST_CANCELLED = "REQUEST_CANCELLED";

    private final PaymentRepository payments;
    private final OutboxWriter outbox;
    private final SimulatorProperties simulator;
    private final Clock clock;

    public PaymentHandler(
        PaymentRepository payments, OutboxWriter outbox, SimulatorProperties simulator, Clock clock) {
        this.payments = payments;
        this.outbox = outbox;
        this.simulator = simulator;
        this.clock = clock;
    }

    @Override
    public void handle(MessageEnvelope<?> envelope) {
        Require.notNull(envelope, "envelope");
        switch (envelope.payload()) {
            case ProcessPaymentCommand command -> process(envelope, command);
            case CancelPaymentCommand command -> cancel(envelope, command);
            default -> throw new UnsupportedMessageException(envelope.type());
        }
    }

    private void process(MessageEnvelope<?> envelope, ProcessPaymentCommand command) {
        Optional<Payment> stored = payments.findByPaymentRequestId(command.paymentRequestId());
        if (stored.isPresent()) {
            if (simulator.mode() != SimulatorMode.NO_REPLY) {
                publish(envelope, stored.get());
            }
            return;
        }
        Payment payment = payments.saveAndFlush(newPayment(command));
        if (repliesToANewRequest()) {
            publish(envelope, payment);
        }
    }

    private void cancel(MessageEnvelope<?> envelope, CancelPaymentCommand command) {
        Optional<Payment> stored = payments.findByPaymentRequestId(command.paymentRequestId());
        String outcome = stored.isPresent() ? cancelStored(stored.get()) : recordCancel(command);
        send(envelope, command.orderId(), MessageTypes.PAYMENT_CANCELLED,
            new PaymentCancelled(command.paymentRequestId(), command.orderId(), outcome));
    }

    private String recordCancel(CancelPaymentCommand command) {
        payments.saveAndFlush(Payment.cancelled(command.paymentRequestId(), command.orderId(), clock.instant()));
        return PaymentCancelled.CANCELLED;
    }

    private String cancelStored(Payment payment) {
        return switch (payment.getStatus()) {
            case CHARGED -> refund(payment);
            case REFUNDED -> PaymentCancelled.REFUNDED;
            case DECLINED, CANCELLED -> PaymentCancelled.CANCELLED;
        };
    }

    private String refund(Payment payment) {
        payment.refund(clock.instant());
        payments.saveAndFlush(payment);
        return PaymentCancelled.REFUNDED;
    }

    private Payment newPayment(ProcessPaymentCommand command) {
        Instant now = clock.instant();
        if (simulator.mode() == SimulatorMode.DECLINE) {
            return Payment.declined(command.paymentRequestId(), command.orderId(), command.amount(), now);
        }
        return Payment.charged(command.paymentRequestId(), command.orderId(), command.amount(), now);
    }

    private boolean repliesToANewRequest() {
        return simulator.mode() == SimulatorMode.SUCCESS || simulator.mode() == SimulatorMode.DECLINE;
    }

    private void publish(MessageEnvelope<?> cause, Payment payment) {
        UUID requestId = payment.getPaymentRequestId();
        UUID orderId = payment.getOrderId();
        switch (payment.getStatus()) {
            case CHARGED -> send(cause, orderId, MessageTypes.PAYMENT_COMPLETED,
                new PaymentCompleted(requestId, orderId, payment.getAmount()));
            case DECLINED -> send(cause, orderId, MessageTypes.PAYMENT_DECLINED,
                new PaymentDeclined(requestId, orderId, CARD_DECLINED));
            case REFUNDED, CANCELLED -> send(cause, orderId, MessageTypes.PAYMENT_DECLINED,
                new PaymentDeclined(requestId, orderId, REQUEST_CANCELLED));
        }
    }

    private void send(MessageEnvelope<?> cause, UUID orderId, String type, Object payload) {
        MessageEnvelope<Object> event = MessageEnvelope.of(cause.correlationId(), type, payload);
        outbox.write(Topics.PAYMENT_EVENTS, orderId.toString(), event);
    }
}
