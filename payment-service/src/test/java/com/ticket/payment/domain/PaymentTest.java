package com.ticket.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class PaymentTest {

    private static final UUID REQUEST_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");
    private static final UUID ORDER_ID = UUID.fromString("c3e1f6a8-2b94-4d57-9a0e-6f8d1b7c4e23");
    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant CREATED = Instant.parse("2026-12-08T10:15:30Z");
    private static final Instant LATER = CREATED.plusSeconds(5);

    @Test
    void createsAChargedPayment() {
        Payment payment = charged();

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CHARGED);
            softly.assertThat(payment.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void createsADeclinedPayment() {
        Payment payment = Payment.declined(REQUEST_ID, ORDER_ID, AMOUNT, CREATED);

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.DECLINED);
            softly.assertThat(payment.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void createsACancelledPaymentWithoutAnAmount() {
        Payment payment = cancelled();

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            softly.assertThat(payment.getAmount()).isNull();
        });
    }

    @Test
    void createsAnId() {
        assertThat(charged().getId()).isNotNull();
    }

    @Test
    void keepsTheRequestAndTheOrder() {
        Payment payment = charged();

        assertSoftly(softly -> {
            softly.assertThat(payment.getPaymentRequestId()).isEqualTo(REQUEST_ID);
            softly.assertThat(payment.getOrderId()).isEqualTo(ORDER_ID);
        });
    }

    @Test
    void setsTheTimestampsOnCreation() {
        Payment payment = charged();

        assertSoftly(softly -> {
            softly.assertThat(payment.getCreatedAt()).isEqualTo(CREATED);
            softly.assertThat(payment.getUpdatedAt()).isEqualTo(CREATED);
        });
    }

    @Test
    void setsTheTimestampsOfACancelledPayment() {
        Payment payment = cancelled();

        assertSoftly(softly -> {
            softly.assertThat(payment.getCreatedAt()).isEqualTo(CREATED);
            softly.assertThat(payment.getUpdatedAt()).isEqualTo(CREATED);
        });
    }

    @Test
    void rejectsAMissingPaymentRequestId() {
        assertThatThrownBy(() -> Payment.charged(null, ORDER_ID, AMOUNT, CREATED))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("paymentRequestId");
    }

    @Test
    void rejectsAMissingOrderId() {
        assertThatThrownBy(() -> Payment.charged(REQUEST_ID, null, AMOUNT, CREATED))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("orderId");
    }

    @Test
    void rejectsAMissingAmount() {
        assertThatThrownBy(() -> Payment.charged(REQUEST_ID, ORDER_ID, null, CREATED))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("amount");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1"})
    void rejectsAnAmountOfZeroOrLess(String value) {
        BigDecimal amount = new BigDecimal(value);

        assertThatThrownBy(() -> Payment.charged(REQUEST_ID, ORDER_ID, amount, CREATED))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("amount must be positive");
    }

    @Test
    void rejectsAMissingAmountOfADeclinedPayment() {
        assertThatThrownBy(() -> Payment.declined(REQUEST_ID, ORDER_ID, null, CREATED))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("amount");
    }

    @Test
    void rejectsAnAmountOfZeroOfADeclinedPayment() {
        assertThatThrownBy(() -> Payment.declined(REQUEST_ID, ORDER_ID, BigDecimal.ZERO, CREATED))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("amount must be positive");
    }

    @Test
    void rejectsAMissingPaymentRequestIdOfACancelledPayment() {
        assertThatThrownBy(() -> Payment.cancelled(null, ORDER_ID, CREATED))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("paymentRequestId");
    }

    @Test
    void rejectsAMissingOrderIdOfACancelledPayment() {
        assertThatThrownBy(() -> Payment.cancelled(REQUEST_ID, null, CREATED))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("orderId");
    }

    @Test
    void rejectsAMissingTime() {
        assertThatThrownBy(() -> Payment.charged(REQUEST_ID, ORDER_ID, AMOUNT, null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("now");
    }

    @Test
    void rejectsAMissingTimeOfACancelledPayment() {
        assertThatThrownBy(() -> Payment.cancelled(REQUEST_ID, ORDER_ID, null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("now");
    }

    @Test
    void refundsAChargedPayment() {
        Payment payment = charged();

        payment.refund(LATER);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void keepsTheAmountWhenItIsRefunded() {
        Payment payment = charged();

        payment.refund(LATER);

        assertThat(payment.getAmount()).isEqualByComparingTo("49.9000");
    }

    @Test
    void setsTheUpdateTimeWhenItIsRefunded() {
        Payment payment = charged();

        payment.refund(LATER);

        assertSoftly(softly -> {
            softly.assertThat(payment.getUpdatedAt()).isEqualTo(LATER);
            softly.assertThat(payment.getCreatedAt()).isEqualTo(CREATED);
        });
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"DECLINED", "REFUNDED", "CANCELLED"})
    void cannotRefundUnlessItIsCharged(PaymentStatus status) {
        Payment payment = inState(status);

        assertThatThrownBy(() -> payment.refund(LATER))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Only a charged payment can be refunded, but the payment is " + status);
    }

    @Test
    void staysUnchangedAfterAnIllegalRefund() {
        Payment payment = Payment.declined(REQUEST_ID, ORDER_ID, AMOUNT, CREATED);

        catchThrowable(() -> payment.refund(LATER));

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.DECLINED);
            softly.assertThat(payment.getUpdatedAt()).isEqualTo(CREATED);
        });
    }

    @Test
    void rejectsAMissingTimeOfARefund() {
        Payment payment = charged();

        assertThatThrownBy(() -> payment.refund(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("now");
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CHARGED);
    }

    private static Payment charged() {
        return Payment.charged(REQUEST_ID, ORDER_ID, AMOUNT, CREATED);
    }

    private static Payment cancelled() {
        return Payment.cancelled(REQUEST_ID, ORDER_ID, CREATED);
    }

    private static Payment inState(PaymentStatus status) {
        return switch (status) {
            case CHARGED -> charged();
            case DECLINED -> Payment.declined(REQUEST_ID, ORDER_ID, AMOUNT, CREATED);
            case REFUNDED -> {
                Payment payment = charged();
                payment.refund(LATER);
                yield payment;
            }
            case CANCELLED -> cancelled();
        };
    }
}
