package com.ticket.order.service;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Require;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ConfirmSeatCommand;
import com.ticket.events.inventory.ReleaseSeatCommand;
import com.ticket.events.inventory.SeatConfirmFailed;
import com.ticket.events.inventory.SeatConfirmed;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.events.inventory.SeatHoldExpired;
import com.ticket.events.inventory.SeatHoldRejected;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.time.Clock;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class OrderSaga implements OrderEventHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(OrderSaga.class);

    private final OrderRepository orders;
    private final OutboxWriter outbox;
    private final Clock clock;
    private final PaymentRetryProperties retryProperties;

    public OrderSaga(OrderRepository orders, OutboxWriter outbox, Clock clock, PaymentRetryProperties retryProperties) {
        this.orders = orders;
        this.outbox = outbox;
        this.clock = clock;
        this.retryProperties = retryProperties;
    }

    @Override
    public void handle(MessageEnvelope<?> envelope) {
        Require.notNull(envelope, "envelope");
        switch (envelope.payload()) {
            case SeatHeld event -> onSeatHeld(envelope, event);
            case SeatHoldRejected event -> onSeatHoldRejected(envelope, event);
            case PaymentCompleted event -> onPaymentCompleted(envelope, event);
            case PaymentDeclined event -> onPaymentDeclined(envelope, event);
            case PaymentCancelled event -> onPaymentCancelled(event);
            case SeatConfirmed event -> onSeatConfirmed(envelope, event);
            case SeatConfirmFailed event -> onSeatConfirmFailed(envelope, event);
            case SeatHoldExpired event -> onSeatHoldExpired(envelope, event);
            default -> throw new UnsupportedMessageException(envelope.type());
        }
    }

    private void onSeatHeld(MessageEnvelope<?> envelope, SeatHeld event) {
        Order order = find(event.orderId());
        if (order.getStatus() != OrderStatus.PENDING) {
            ignore(envelope, order);
            return;
        }
        order.awaitPayment(event.price(), clock.instant().plus(retryProperties.timeout()));
        orders.saveAndFlush(order);
        send(envelope, Topics.PAYMENT_COMMANDS, order, MessageTypes.PROCESS_PAYMENT_COMMAND,
            new ProcessPaymentCommand(order.getId(), order.getId(), event.price()));
    }

    private void onSeatHoldRejected(MessageEnvelope<?> envelope, SeatHoldRejected event) {
        Order order = find(event.orderId());
        if (order.getStatus() != OrderStatus.PENDING) {
            ignore(envelope, order);
            return;
        }
        order.cancel(CancelReason.SEAT_UNAVAILABLE);
        orders.saveAndFlush(order);
    }

    private void onPaymentCompleted(MessageEnvelope<?> envelope, PaymentCompleted event) {
        Order order = find(event.orderId());
        switch (order.getStatus()) {
            case AWAITING_PAYMENT -> confirmPayment(envelope, order);
            case CANCELLED -> refundLatePayment(envelope, order);
            default -> ignore(envelope, order);
        }
    }

    private void confirmPayment(MessageEnvelope<?> envelope, Order order) {
        if (order.isPaymentCompleted()) {
            ignore(envelope, order, "the payment completed already");
            return;
        }
        order.markPaymentCompleted(clock.instant());
        orders.saveAndFlush(order);
        send(envelope, Topics.INVENTORY_COMMANDS, order, MessageTypes.CONFIRM_SEAT_COMMAND,
            new ConfirmSeatCommand(order.getId(), order.getEventId(), order.getSeatId()));
    }

    private void refundLatePayment(MessageEnvelope<?> envelope, Order order) {
        LOGGER.info("The payment of the cancelled order {} completed late and is refunded", order.getId());
        send(envelope, Topics.PAYMENT_COMMANDS, order, MessageTypes.CANCEL_PAYMENT_COMMAND,
            new CancelPaymentCommand(order.getId(), order.getId()));
    }

    private void onPaymentDeclined(MessageEnvelope<?> envelope, PaymentDeclined event) {
        Order order = find(event.orderId());
        if (order.getStatus() != OrderStatus.AWAITING_PAYMENT) {
            ignore(envelope, order);
            return;
        }
        order.cancel(CancelReason.PAYMENT_DECLINED);
        orders.saveAndFlush(order);
        send(envelope, Topics.INVENTORY_COMMANDS, order, MessageTypes.RELEASE_SEAT_COMMAND,
            new ReleaseSeatCommand(order.getId(), order.getEventId(), order.getSeatId()));
    }

    private void onPaymentCancelled(PaymentCancelled event) {
        Order order = find(event.orderId());
        LOGGER.info("The payment of order {} is cancelled with the outcome {} and the order is {}",
            order.getId(), event.outcome(), order.getStatus());
    }

    private void onSeatConfirmed(MessageEnvelope<?> envelope, SeatConfirmed event) {
        Order order = find(event.orderId());
        if (order.getStatus() != OrderStatus.AWAITING_PAYMENT) {
            ignore(envelope, order);
            return;
        }
        order.confirm();
        orders.saveAndFlush(order);
    }

    private void onSeatConfirmFailed(MessageEnvelope<?> envelope, SeatConfirmFailed event) {
        Order order = find(event.orderId());
        if (order.getStatus() != OrderStatus.AWAITING_PAYMENT) {
            ignore(envelope, order);
            return;
        }
        cancelAndRefund(envelope, order, CancelReason.SEAT_LOST);
    }

    private void onSeatHoldExpired(MessageEnvelope<?> envelope, SeatHoldExpired event) {
        Order order = find(event.orderId());
        if (order.getStatus() != OrderStatus.AWAITING_PAYMENT) {
            ignore(envelope, order);
            return;
        }
        if (order.isPaymentCompleted()) {
            ignore(envelope, order, "the payment completed already, so the confirm of the seat decides");
            return;
        }
        cancelAndRefund(envelope, order, CancelReason.HOLD_EXPIRED);
    }

    private void cancelAndRefund(MessageEnvelope<?> envelope, Order order, CancelReason reason) {
        order.cancel(reason);
        orders.saveAndFlush(order);
        send(envelope, Topics.PAYMENT_COMMANDS, order, MessageTypes.CANCEL_PAYMENT_COMMAND,
            new CancelPaymentCommand(order.getId(), order.getId()));
    }

    private Order find(UUID orderId) {
        return orders.findById(orderId).orElseThrow(() -> new UnknownOrderException(orderId));
    }

    private void send(MessageEnvelope<?> cause, String topic, Order order, String type, Object payload) {
        MessageEnvelope<Object> command = MessageEnvelope.of(cause.correlationId(), type, payload);
        outbox.write(topic, order.getId().toString(), command);
    }

    private static void ignore(MessageEnvelope<?> envelope, Order order) {
        ignore(envelope, order, "the order is " + order.getStatus());
    }

    private static void ignore(MessageEnvelope<?> envelope, Order order, String reason) {
        LOGGER.warn("Ignored {} {} for order {}: {}", envelope.type(), envelope.messageId(), order.getId(), reason);
    }
}
