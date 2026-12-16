package com.ticket.order.service;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ReleaseSeatCommand;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

@Service
public class PaymentRetry {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRetry.class);
    private static final String CORRELATION_ID = "correlationId";
    private static final int BATCH_SIZE = 50;

    private final OrderRepository orders;
    private final OutboxWriter outbox;
    private final TransactionAttempts attempts;
    private final PaymentRetryProperties properties;
    private final Clock clock;

    public PaymentRetry(
        OrderRepository orders,
        OutboxWriter outbox,
        TransactionAttempts attempts,
        PaymentRetryProperties properties,
        Clock clock) {
        this.orders = orders;
        this.outbox = outbox;
        this.attempts = attempts;
        this.properties = properties;
        this.clock = clock;
    }

    public int retryOverdueOrders() {
        List<UUID> candidates =
            orders.findIdsOverdueForPaymentRetry(clock.instant(), Order.MAX_PAYMENT_ATTEMPTS, BATCH_SIZE);
        return work(candidates, this::retryInTransaction, "retried");
    }

    public int cancelUnresolvedOrders() {
        List<UUID> candidates =
            orders.findIdsOverdueAndExhausted(clock.instant(), Order.MAX_PAYMENT_ATTEMPTS, BATCH_SIZE);
        return work(candidates, this::cancelInTransaction, "cancelled");
    }

    private int work(List<UUID> candidates, OrderWork work, String doneWord) {
        int done = 0;
        for (UUID orderId : candidates) {
            if (inItsOwnTransaction(orderId, work, doneWord)) {
                done++;
            }
        }
        return done;
    }

    private boolean inItsOwnTransaction(UUID orderId, OrderWork work, String doneWord) {
        String correlationId = UUID.randomUUID().toString();
        MDC.put(CORRELATION_ID, correlationId);
        try {
            Supplier<Boolean> transaction = () -> work.run(orderId, correlationId);
            return attempts.run(transaction);
        } catch (RuntimeException e) {
            LOGGER.warn("The payment of order {} was not {}: {}", orderId, doneWord, e.getMessage());
            return false;
        } finally {
            MDC.remove(CORRELATION_ID);
        }
    }

    private boolean retryInTransaction(UUID orderId, String correlationId) {
        Instant now = clock.instant();
        Optional<Order> found = orders.findById(orderId);
        if (found.isEmpty() || !isDue(found.get(), now)) {
            return false;
        }
        Order order = found.get();
        order.retryPayment(now.plus(properties.timeout()));
        orders.saveAndFlush(order);
        write(Topics.PAYMENT_COMMANDS, order, MessageTypes.PROCESS_PAYMENT_COMMAND,
            new ProcessPaymentCommand(order.getId(), order.getId(), order.getAmount()), correlationId);
        LOGGER.info("Retrying the payment of order {}: attempt {}", order.getId(), order.getPaymentAttempts());
        return true;
    }

    private boolean cancelInTransaction(UUID orderId, String correlationId) {
        Instant now = clock.instant();
        Optional<Order> found = orders.findById(orderId);
        if (found.isEmpty() || !isUnresolved(found.get(), now)) {
            return false;
        }
        Order order = found.get();
        order.cancel(CancelReason.PAYMENT_UNRESOLVED);
        orders.saveAndFlush(order);
        write(Topics.INVENTORY_COMMANDS, order, MessageTypes.RELEASE_SEAT_COMMAND,
            new ReleaseSeatCommand(order.getId(), order.getEventId(), order.getSeatId()), correlationId);
        write(Topics.PAYMENT_COMMANDS, order, MessageTypes.CANCEL_PAYMENT_COMMAND,
            new CancelPaymentCommand(order.getId(), order.getId()), correlationId);
        LOGGER.warn("The payment of order {} has no reply after {} attempts, the order is cancelled",
            order.getId(), order.getPaymentAttempts());
        return true;
    }

    private void write(String topic, Order order, String type, Object payload, String correlationId) {
        MessageEnvelope<Object> command = MessageEnvelope.of(correlationId, type, payload);
        outbox.write(topic, order.getId().toString(), command);
    }

    private static boolean isDue(Order order, Instant now) {
        return isOverdue(order, now) && order.getPaymentAttempts() < Order.MAX_PAYMENT_ATTEMPTS;
    }

    private static boolean isUnresolved(Order order, Instant now) {
        return isOverdue(order, now) && order.getPaymentAttempts() >= Order.MAX_PAYMENT_ATTEMPTS;
    }

    private static boolean isOverdue(Order order, Instant now) {
        return order.getStatus() == OrderStatus.AWAITING_PAYMENT
            && !order.isPaymentCompleted()
            && order.getPaymentDeadline() != null
            && order.getPaymentDeadline().isBefore(now);
    }

    @FunctionalInterface
    private interface OrderWork {

        boolean run(UUID orderId, String correlationId);
    }
}
