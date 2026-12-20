package com.ticket.system;

import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class SystemObservations {

    private static final String EVENT_ID = "evt-system";
    private static final Duration SETTLE = Duration.ofSeconds(60);

    private final SystemStack stack;

    SystemObservations(SystemStack stack) {
        this.stack = stack;
    }

    String seatStatus(String seat) {
        return stack.text(Service.INVENTORY,
            "SELECT status FROM seat_inventory WHERE event_id = ? AND seat_id = ?", EVENT_ID, seat);
    }

    String seatHolder(String seat) {
        return stack.text(Service.INVENTORY,
            "SELECT held_by_order_id FROM seat_inventory WHERE event_id = ? AND seat_id = ?", EVENT_ID, seat);
    }

    String paymentStatus(UUID orderId) {
        if (paymentRows(orderId) == 0L) {
            return null;
        }
        return stack.text(Service.PAYMENT, "SELECT status FROM payment WHERE order_id = ?", orderId);
    }

    long paymentRows(UUID orderId) {
        return stack.count(Service.PAYMENT, "SELECT count(*) FROM payment WHERE order_id = ?", orderId);
    }

    long paymentsWithStatus(UUID orderId, String status) {
        return stack.count(Service.PAYMENT,
            "SELECT count(*) FROM payment WHERE order_id = ? AND status = ?", orderId, status);
    }

    int attempts(UUID orderId) {
        return (int) stack.count(Service.ORDER, "SELECT payment_attempts FROM orders WHERE id = ?", orderId);
    }

    boolean marked(UUID orderId) {
        return stack.count(Service.ORDER,
            "SELECT count(*) FROM orders WHERE id = ? AND payment_completed_at IS NOT NULL", orderId) == 1L;
    }

    long orderMessages(UUID orderId, String type) {
        return stack.count(Service.ORDER,
            "SELECT count(*) FROM outbox_event WHERE message_key = ? AND payload->>'type' = ?",
            orderId.toString(), type);
    }

    long paymentMessages(UUID orderId, String type) {
        return stack.count(Service.PAYMENT,
            "SELECT count(*) FROM outbox_event WHERE message_key = ? AND payload->>'type' = ?",
            orderId.toString(), type);
    }

    long inventoryMessages(UUID orderId, String type) {
        return stack.count(Service.INVENTORY, """
            SELECT count(*) FROM outbox_event
            WHERE payload->>'type' = ? AND payload->'payload'->>'orderId' = ?
            """, type, orderId.toString());
    }

    String confirmFailedReason(UUID orderId) {
        if (inventoryMessages(orderId, "SeatConfirmFailed") == 0L) {
            return null;
        }
        return stack.text(Service.INVENTORY, """
            SELECT payload->'payload'->>'reason' FROM outbox_event
            WHERE payload->>'type' = 'SeatConfirmFailed' AND payload->'payload'->>'orderId' = ?
            """, orderId.toString());
    }

    void waitFor(BooleanSupplier condition) {
        await().atMost(SETTLE).pollInterval(Duration.ofMillis(300)).until(condition::getAsBoolean);
    }
}
