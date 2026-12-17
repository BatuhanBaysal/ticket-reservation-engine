package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.SeatConfirmFailed;
import com.ticket.events.inventory.SeatHoldExpired;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

class OrderSagaCompensationTest {

    private static final Instant NOW = Instant.parse("2026-12-17T10:00:00Z");
    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final String CORRELATION_ID = "c-7f3a91";

    private final OrderRepository orders = mock(OrderRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final OrderSaga saga = new OrderSaga(orders, outbox, Clock.fixed(NOW, ZoneOffset.UTC),
        new PaymentRetryProperties(true, Duration.ofSeconds(5), Duration.ofSeconds(30)));

    @Test
    void cancelsTheOrderOnSeatConfirmFailed() {
        Order order = given(awaitingPayment());

        saga.handle(seatConfirmFailed(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(CancelReason.SEAT_LOST);
        });
    }

    @Test
    void sendsCancelPaymentCommandOnSeatConfirmFailed() {
        Order order = given(awaitingPayment());

        saga.handle(seatConfirmFailed(order.getId()));

        MessageEnvelope<?> command = written(order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.CANCEL_PAYMENT_COMMAND);
            softly.assertThat(command.payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
        });
    }

    @Test
    void keepsTheCorrelationIdOfSeatConfirmFailedInTheCommand() {
        Order order = given(awaitingPayment());

        saga.handle(seatConfirmFailed(order.getId()));

        assertThat(written(order).correlationId()).isEqualTo(CORRELATION_ID);
    }

    @Test
    void savesTheOrderOnSeatConfirmFailed() {
        Order order = given(awaitingPayment());

        saga.handle(seatConfirmFailed(order.getId()));

        verify(orders).saveAndFlush(order);
    }

    @Test
    void cancelsAPaidOrderOnSeatConfirmFailed() {
        Order order = given(paid());

        saga.handle(seatConfirmFailed(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(written(order).payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
        });
    }

    @Test
    void keepsThePaymentMarkWhenSeatConfirmFailedCancelsTheOrder() {
        Order order = given(paid());

        saga.handle(seatConfirmFailed(order.getId()));

        assertThat(order.getPaymentCompletedAt()).isNotNull();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void ignoresSeatConfirmFailedUnlessTheOrderAwaitsPayment(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(seatConfirmFailed(order.getId()));

        assertIgnored(order, status);
    }

    @Test
    void cancelsTheOrderOnSeatHoldExpired() {
        Order order = given(awaitingPayment());

        saga.handle(seatHoldExpired(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(CancelReason.HOLD_EXPIRED);
        });
    }

    @Test
    void sendsCancelPaymentCommandOnSeatHoldExpired() {
        Order order = given(awaitingPayment());

        saga.handle(seatHoldExpired(order.getId()));

        MessageEnvelope<?> command = written(order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.CANCEL_PAYMENT_COMMAND);
            softly.assertThat(command.payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
        });
    }

    @Test
    void keepsTheCorrelationIdOfSeatHoldExpiredInTheCommand() {
        Order order = given(awaitingPayment());

        saga.handle(seatHoldExpired(order.getId()));

        assertThat(written(order).correlationId()).isEqualTo(CORRELATION_ID);
    }

    @Test
    void savesTheOrderOnSeatHoldExpired() {
        Order order = given(awaitingPayment());

        saga.handle(seatHoldExpired(order.getId()));

        verify(orders).saveAndFlush(order);
    }

    @Test
    void ignoresSeatHoldExpiredAfterThePaymentCompleted() {
        Order order = given(paid());

        saga.handle(seatHoldExpired(order.getId()));

        assertIgnored(order, OrderStatus.AWAITING_PAYMENT);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void ignoresSeatHoldExpiredUnlessTheOrderAwaitsPayment(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(seatHoldExpired(order.getId()));

        assertIgnored(order, status);
    }

    private Order given(Order order) {
        when(orders.findById(order.getId())).thenReturn(Optional.of(order));
        return order;
    }

    private MessageEnvelope<?> written(Order order) {
        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox, times(1)).write(eq(Topics.PAYMENT_COMMANDS), eq(order.getId().toString()), captor.capture());
        return captor.getValue();
    }

    private void assertIgnored(Order order, OrderStatus before) {
        assertThat(order.getStatus()).isEqualTo(before);
        verifyNoInteractions(outbox);
        verify(orders, never()).saveAndFlush(any());
    }

    private static Order pending() {
        return Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
    }

    private static Order awaitingPayment() {
        Order order = pending();
        order.awaitPayment(PRICE, NOW.plusSeconds(30));
        return order;
    }

    private static Order paid() {
        Order order = awaitingPayment();
        order.markPaymentCompleted(NOW.minusSeconds(5));
        return order;
    }

    private static Order inState(OrderStatus status) {
        Order order = pending();
        switch (status) {
            case PENDING -> { }
            case AWAITING_PAYMENT -> order.awaitPayment(PRICE, NOW.plusSeconds(30));
            case CONFIRMED -> {
                order.awaitPayment(PRICE, NOW.plusSeconds(30));
                order.confirm();
            }
            case CANCELLED -> order.cancel(CancelReason.SEAT_UNAVAILABLE);
        }
        return order;
    }

    private static MessageEnvelope<SeatConfirmFailed> seatConfirmFailed(UUID orderId) {
        return envelope(MessageTypes.SEAT_CONFIRM_FAILED,
            new SeatConfirmFailed(orderId, "evt-001", "A-12", SeatConfirmFailed.SEAT_TAKEN));
    }

    private static MessageEnvelope<SeatHoldExpired> seatHoldExpired(UUID orderId) {
        return envelope(MessageTypes.SEAT_HOLD_EXPIRED, new SeatHoldExpired(orderId, "evt-001", "A-12"));
    }

    private static <T> MessageEnvelope<T> envelope(String type, T payload) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, type, NOW, payload);
    }
}
