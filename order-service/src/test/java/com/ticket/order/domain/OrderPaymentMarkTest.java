package com.ticket.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class OrderPaymentMarkTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant DEADLINE = Instant.parse("2026-12-14T10:15:30Z");
    private static final Instant FIRST = Instant.parse("2026-12-14T10:15:10Z");
    private static final Instant SECOND = FIRST.plusSeconds(5);

    @Test
    void startsWithoutAMark() {
        Order order = pending();

        assertSoftly(softly -> {
            softly.assertThat(order.getPaymentCompletedAt()).isNull();
            softly.assertThat(order.isPaymentCompleted()).isFalse();
        });
    }

    @Test
    void hasNoMarkYetWhenItAwaitsPayment() {
        Order order = awaitingPayment();

        assertThat(order.isPaymentCompleted()).isFalse();
    }

    @Test
    void recordsTheMarkOfAnOrderThatAwaitsPayment() {
        Order order = awaitingPayment();

        order.markPaymentCompleted(FIRST);

        assertSoftly(softly -> {
            softly.assertThat(order.getPaymentCompletedAt()).isEqualTo(FIRST);
            softly.assertThat(order.isPaymentCompleted()).isTrue();
        });
    }

    @Test
    void keepsTheFirstMark() {
        Order order = awaitingPayment();
        order.markPaymentCompleted(FIRST);

        order.markPaymentCompleted(SECOND);

        assertThat(order.getPaymentCompletedAt()).isEqualTo(FIRST);
    }

    @Test
    void changesNoStateWhenItRecordsTheMark() {
        Order order = awaitingPayment();

        order.markPaymentCompleted(FIRST);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void rejectsAMarkUnlessTheOrderAwaitsPayment(OrderStatus status) {
        Order order = inState(status);

        assertThatThrownBy(() -> order.markPaymentCompleted(FIRST))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Only an order that awaits payment can record a completed payment, but the order is "
                + status);
    }

    @Test
    void staysUnchangedAfterARejectedMark() {
        Order order = pending();

        try {
            order.markPaymentCompleted(FIRST);
        } catch (IllegalStateException expected) {
            assertSoftly(softly -> {
                softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
                softly.assertThat(order.getPaymentCompletedAt()).isNull();
            });
        }
    }

    @Test
    void rejectsAMissingTime() {
        Order order = awaitingPayment();

        assertThatThrownBy(() -> order.markPaymentCompleted(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("paymentCompletedAt");
        assertThat(order.isPaymentCompleted()).isFalse();
    }

    @Test
    void keepsTheMarkWhenTheOrderIsConfirmed() {
        Order order = awaitingPayment();
        order.markPaymentCompleted(FIRST);

        order.confirm();

        assertThat(order.getPaymentCompletedAt()).isEqualTo(FIRST);
    }

    @Test
    void keepsTheMarkWhenTheOrderIsCancelled() {
        Order order = awaitingPayment();
        order.markPaymentCompleted(FIRST);

        order.cancel(CancelReason.SEAT_LOST);

        assertThat(order.getPaymentCompletedAt()).isEqualTo(FIRST);
    }

    private static Order pending() {
        return Order.pending("key-1", "cust-1", "evt-001", "A-12");
    }

    private static Order awaitingPayment() {
        Order order = pending();
        order.awaitPayment(AMOUNT, DEADLINE);
        return order;
    }

    private static Order inState(OrderStatus status) {
        Order order = pending();
        switch (status) {
            case PENDING -> { }
            case AWAITING_PAYMENT -> order.awaitPayment(AMOUNT, DEADLINE);
            case CONFIRMED -> {
                order.awaitPayment(AMOUNT, DEADLINE);
                order.confirm();
            }
            case CANCELLED -> order.cancel(CancelReason.SEAT_UNAVAILABLE);
        }
        return order;
    }
}
