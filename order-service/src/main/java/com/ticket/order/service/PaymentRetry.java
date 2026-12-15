package com.ticket.order.service;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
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
        int retried = 0;
        for (UUID orderId : candidates) {
            if (retry(orderId)) {
                retried++;
            }
        }
        return retried;
    }

    private boolean retry(UUID orderId) {
        String correlationId = UUID.randomUUID().toString();
        MDC.put(CORRELATION_ID, correlationId);
        try {
            return attempts.run(() -> retryInTransaction(orderId, correlationId));
        } catch (RuntimeException e) {
            LOGGER.warn("The payment of order {} was not retried: {}", orderId, e.getMessage());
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
        MessageEnvelope<ProcessPaymentCommand> command = MessageEnvelope.of(
            correlationId,
            MessageTypes.PROCESS_PAYMENT_COMMAND,
            new ProcessPaymentCommand(order.getId(), order.getId(), order.getAmount()));
        outbox.write(Topics.PAYMENT_COMMANDS, order.getId().toString(), command);
        LOGGER.info("Retrying the payment of order {}: attempt {}", order.getId(), order.getPaymentAttempts());
        return true;
    }

    private static boolean isDue(Order order, Instant now) {
        return order.getStatus() == OrderStatus.AWAITING_PAYMENT
            && !order.isPaymentCompleted()
            && order.getPaymentAttempts() < Order.MAX_PAYMENT_ATTEMPTS
            && order.getPaymentDeadline() != null
            && order.getPaymentDeadline().isBefore(now);
    }
}
