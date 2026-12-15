package com.ticket.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class OrderPaymentRetryTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant FIRST_DEADLINE = Instant.parse("2026-12-15T10:00:30Z");
    private static final Instant NEXT_DEADLINE = Instant.parse("2026-12-15T10:01:00Z");

    @Test
    void addsAnAttempt() {
        Order order = awaitingPayment();

        order.retryPayment(NEXT_DEADLINE);

        assertThat(order.getPaymentAttempts()).isEqualTo(2);
    }

    @Test
    void setsTheNewDeadline() {
        Order order = awaitingPayment();

        order.retryPayment(NEXT_DEADLINE);

        assertThat(order.getPaymentDeadline()).isEqualTo(NEXT_DEADLINE);
    }

    @Test
    void allowsTheThirdAttempt() {
        Order order = awaitingPayment();
        order.retryPayment(NEXT_DEADLINE);

        order.retryPayment(NEXT_DEADLINE.plusSeconds(30));

        assertThat(order.getPaymentAttempts()).isEqualTo(3);
    }

    @Test
    void keepsTheStateAndTheAmount() {
        Order order = awaitingPayment();

        order.retryPayment(NEXT_DEADLINE);

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(order.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void rejectsAFourthAttempt() {
        Order order = exhausted();

        assertThatThrownBy(() -> order.retryPayment(NEXT_DEADLINE.plusSeconds(60)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("The payment was tried 3 times already");
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void rejectsARetryUnlessTheOrderAwaitsPayment(OrderStatus status) {
        Order order = inState(status);

        assertThatThrownBy(() -> order.retryPayment(NEXT_DEADLINE))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Only an order that awaits payment can retry the payment, but the order is " + status);
    }

    @Test
    void rejectsARetryOfAPaidOrder() {
        Order order = awaitingPayment();
        order.markPaymentCompleted(FIRST_DEADLINE.minusSeconds(10));

        assertThatThrownBy(() -> order.retryPayment(NEXT_DEADLINE))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("The payment of this order completed already");
    }

    @Test
    void rejectsAMissingDeadline() {
        Order order = awaitingPayment();

        assertThatThrownBy(() -> order.retryPayment(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("paymentDeadline");
        assertThat(order.getPaymentAttempts()).isEqualTo(1);
    }

    @Test
    void staysUnchangedAfterARejectedRetry() {
        Order order = exhausted();
        Instant deadline = order.getPaymentDeadline();

        try {
            order.retryPayment(NEXT_DEADLINE.plusSeconds(60));
        } catch (IllegalStateException expected) {
            assertSoftly(softly -> {
                softly.assertThat(order.getPaymentAttempts()).isEqualTo(3);
                softly.assertThat(order.getPaymentDeadline()).isEqualTo(deadline);
            });
        }
    }

    @Test
    void allowsThreeAttemptsAtMost() {
        assertThat(Order.MAX_PAYMENT_ATTEMPTS).isEqualTo(3);
    }

    private static Order pending() {
        return Order.pending("key-1", "cust-1", "evt-001", "A-12");
    }

    private static Order awaitingPayment() {
        Order order = pending();
        order.awaitPayment(AMOUNT, FIRST_DEADLINE);
        return order;
    }

    private static Order exhausted() {
        Order order = awaitingPayment();
        order.retryPayment(NEXT_DEADLINE);
        order.retryPayment(NEXT_DEADLINE.plusSeconds(30));
        return order;
    }

    private static Order inState(OrderStatus status) {
        Order order = pending();
        switch (status) {
            case PENDING -> { }
            case AWAITING_PAYMENT -> order.awaitPayment(AMOUNT, FIRST_DEADLINE);
            case CONFIRMED -> {
                order.awaitPayment(AMOUNT, FIRST_DEADLINE);
                order.confirm();
            }
            case CANCELLED -> order.cancel(CancelReason.SEAT_UNAVAILABLE);
        }
        return order;
    }
}
