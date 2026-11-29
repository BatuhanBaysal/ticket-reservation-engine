package com.ticket.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class OrderTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant DEADLINE = Instant.parse("2026-11-29T10:15:30Z");

    @Test
    void startsAsPending() {
        Order order = pending();

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
    }

    @Test
    void createsAnId() {
        Order order = pending();

        assertThat(order.getId()).isNotNull();
    }

    @Test
    void keepsTheFieldsOfTheRequest() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");

        assertSoftly(softly -> {
            softly.assertThat(order.getIdempotencyKey()).isEqualTo("key-1");
            softly.assertThat(order.getCustomerId()).isEqualTo("cust-1");
            softly.assertThat(order.getEventId()).isEqualTo("evt-001");
            softly.assertThat(order.getSeatId()).isEqualTo("A-12");
        });
    }

    @Test
    void startsWithoutAmountReasonDeadlineAndAttempts() {
        Order order = pending();

        assertSoftly(softly -> {
            softly.assertThat(order.getAmount()).isNull();
            softly.assertThat(order.getCancelReason()).isNull();
            softly.assertThat(order.getPaymentDeadline()).isNull();
            softly.assertThat(order.getPaymentAttempts()).isZero();
        });
    }

    @Test
    void rejectsABlankIdempotencyKey() {
        assertThatThrownBy(() -> Order.pending(" ", "cust-1", "evt-001", "A-12"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("idempotencyKey must not be blank");
    }

    @Test
    void rejectsABlankCustomerId() {
        assertThatThrownBy(() -> Order.pending("key-1", " ", "evt-001", "A-12"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("customerId must not be blank");
    }

    @Test
    void rejectsABlankEventId() {
        assertThatThrownBy(() -> Order.pending("key-1", "cust-1", " ", "A-12"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("eventId must not be blank");
    }

    @Test
    void rejectsABlankSeatId() {
        assertThatThrownBy(() -> Order.pending("key-1", "cust-1", "evt-001", " "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("seatId must not be blank");
    }

    @Test
    void rejectsAMissingIdempotencyKey() {
        assertThatThrownBy(() -> Order.pending(null, "cust-1", "evt-001", "A-12"))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("idempotencyKey");
    }

    @Test
    void rejectsAMissingCustomerId() {
        assertThatThrownBy(() -> Order.pending("key-1", null, "evt-001", "A-12"))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("customerId");
    }

    @Test
    void rejectsAMissingEventId() {
        assertThatThrownBy(() -> Order.pending("key-1", "cust-1", null, "A-12"))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("eventId");
    }

    @Test
    void rejectsAMissingSeatId() {
        assertThatThrownBy(() -> Order.pending("key-1", "cust-1", "evt-001", null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("seatId");
    }

    @Test
    void movesFromPendingToAwaitingPayment() {
        Order order = pending();

        order.awaitPayment(AMOUNT, DEADLINE);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
    }

    @Test
    void storesTheAmountWhenItAwaitsPayment() {
        Order order = pending();

        order.awaitPayment(AMOUNT, DEADLINE);

        assertThat(order.getAmount()).isEqualByComparingTo("49.9000");
    }

    @Test
    void storesThePaymentDeadlineWhenItAwaitsPayment() {
        Order order = pending();

        order.awaitPayment(AMOUNT, DEADLINE);

        assertThat(order.getPaymentDeadline()).isEqualTo(DEADLINE);
    }

    @Test
    void startsTheFirstPaymentAttemptWhenItAwaitsPayment() {
        Order order = pending();

        order.awaitPayment(AMOUNT, DEADLINE);

        assertThat(order.getPaymentAttempts()).isEqualTo(1);
    }

    @Test
    void movesFromAwaitingPaymentToConfirmed() {
        Order order = awaitingPayment();

        order.confirm();

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void keepsTheAmountWhenItIsConfirmed() {
        Order order = awaitingPayment();

        order.confirm();

        assertThat(order.getAmount()).isEqualByComparingTo("49.9000");
    }

    @ParameterizedTest
    @EnumSource(CancelReason.class)
    void cancelsAPendingOrderWithEachReason(CancelReason reason) {
        Order order = pending();

        order.cancel(reason);

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(reason);
        });
    }

    @Test
    void cancelsAnOrderThatAwaitsPayment() {
        Order order = awaitingPayment();

        order.cancel(CancelReason.PAYMENT_DECLINED);

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(CancelReason.PAYMENT_DECLINED);
        });
    }

    @Test
    void keepsTheAmountWhenAnOrderThatAwaitsPaymentIsCancelled() {
        Order order = awaitingPayment();

        order.cancel(CancelReason.HOLD_EXPIRED);

        assertThat(order.getAmount()).isEqualByComparingTo("49.9000");
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"AWAITING_PAYMENT", "CONFIRMED", "CANCELLED"})
    void cannotAwaitPaymentUnlessItIsPending(OrderStatus status) {
        Order order = inState(status);

        assertThatThrownBy(() -> order.awaitPayment(AMOUNT, DEADLINE))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Only a pending order can await payment, but the order is " + status);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void cannotBeConfirmedUnlessItAwaitsPayment(OrderStatus status) {
        Order order = inState(status);

        assertThatThrownBy(order::confirm)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Only an order that awaits payment can be confirmed, but the order is " + status);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"CONFIRMED", "CANCELLED"})
    void cannotBeCancelledWhenItIsFinal(OrderStatus status) {
        Order order = inState(status);

        assertThatThrownBy(() -> order.cancel(CancelReason.SEAT_LOST))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Only a pending order or an order that awaits payment can be cancelled, but the order is "
                + status);
    }

    @Test
    void staysUnchangedAfterAnIllegalChange() {
        Order order = confirmed();

        catchThrowable(() -> order.cancel(CancelReason.SEAT_LOST));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(order.getCancelReason()).isNull();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1"})
    void rejectsAnAmountOfZeroOrLess(String value) {
        Order order = pending();
        BigDecimal amount = new BigDecimal(value);

        assertThatThrownBy(() -> order.awaitPayment(amount, DEADLINE))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("amount must be positive");
    }

    @Test
    void rejectsAMissingAmount() {
        Order order = pending();

        assertThatThrownBy(() -> order.awaitPayment(null, DEADLINE))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("amount");
    }

    @Test
    void rejectsAMissingPaymentDeadline() {
        Order order = pending();

        assertThatThrownBy(() -> order.awaitPayment(AMOUNT, null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("paymentDeadline");
    }

    @Test
    void staysPendingWhenAwaitingPaymentIsRejected() {
        Order order = pending();

        catchThrowable(() -> order.awaitPayment(AMOUNT, null));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(order.getAmount()).isNull();
        });
    }

    @Test
    void rejectsAMissingCancelReason() {
        Order order = pending();

        assertThatThrownBy(() -> order.cancel(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("reason");
    }

    private static Order pending() {
        return Order.pending("key-1", "cust-1", "evt-001", "A-12");
    }

    private static Order awaitingPayment() {
        Order order = pending();
        order.awaitPayment(AMOUNT, DEADLINE);
        return order;
    }

    private static Order confirmed() {
        Order order = awaitingPayment();
        order.confirm();
        return order;
    }

    private static Order cancelled() {
        Order order = pending();
        order.cancel(CancelReason.SEAT_UNAVAILABLE);
        return order;
    }

    private static Order inState(OrderStatus status) {
        return switch (status) {
            case PENDING -> pending();
            case AWAITING_PAYMENT -> awaitingPayment();
            case CONFIRMED -> confirmed();
            case CANCELLED -> cancelled();
        };
    }
}
