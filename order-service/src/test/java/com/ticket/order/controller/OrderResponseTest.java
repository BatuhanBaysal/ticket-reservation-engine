package com.ticket.order.controller;

import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class OrderResponseTest {

    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final Instant DEADLINE = Instant.parse("2026-12-04T10:15:30Z");

    @Test
    void mapsAPendingOrder() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");

        OrderResponse response = OrderResponse.from(order);

        assertSoftly(softly -> {
            softly.assertThat(response.orderId()).isEqualTo(order.getId());
            softly.assertThat(response.status()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(response.cancelReason()).isNull();
            softly.assertThat(response.eventId()).isEqualTo("evt-001");
            softly.assertThat(response.seatId()).isEqualTo("A-12");
            softly.assertThat(response.amount()).isNull();
        });
    }

    @Test
    void mapsAnOrderThatAwaitsPayment() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        order.awaitPayment(PRICE, DEADLINE);

        OrderResponse response = OrderResponse.from(order);

        assertSoftly(softly -> {
            softly.assertThat(response.status()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(response.amount()).isEqualByComparingTo("49.9000");
            softly.assertThat(response.cancelReason()).isNull();
        });
    }

    @Test
    void mapsAConfirmedOrder() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        order.awaitPayment(PRICE, DEADLINE);
        order.confirm();

        OrderResponse response = OrderResponse.from(order);

        assertSoftly(softly -> {
            softly.assertThat(response.status()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(response.amount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void mapsACancelledOrder() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        order.cancel(CancelReason.SEAT_UNAVAILABLE);

        OrderResponse response = OrderResponse.from(order);

        assertSoftly(softly -> {
            softly.assertThat(response.status()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(response.cancelReason()).isEqualTo(CancelReason.SEAT_UNAVAILABLE);
            softly.assertThat(response.amount()).isNull();
        });
    }
}
