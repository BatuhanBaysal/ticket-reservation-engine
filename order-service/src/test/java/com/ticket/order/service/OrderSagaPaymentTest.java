package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import com.ticket.events.inventory.ConfirmSeatCommand;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentCompleted;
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

class OrderSagaPaymentTest {

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");
    private static final Instant EARLIER = NOW.minusSeconds(20);
    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final String CORRELATION_ID = "c-7f3a91";

    private final OrderRepository orders = mock(OrderRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final OrderSaga saga = new OrderSaga(orders, outbox, Clock.fixed(NOW, ZoneOffset.UTC),
        new PaymentRetryProperties(true, Duration.ofSeconds(5), Duration.ofSeconds(30)));

    @Test
    void recordsThePaymentMarkOnPaymentCompleted() {
        Order order = given(awaitingPayment());

        saga.handle(paymentCompleted(order.getId()));

        assertThat(order.getPaymentCompletedAt()).isEqualTo(NOW);
    }

    @Test
    void savesTheOrderOnPaymentCompleted() {
        Order order = given(awaitingPayment());

        saga.handle(paymentCompleted(order.getId()));

        verify(orders).saveAndFlush(order);
    }

    @Test
    void sendsOneConfirmSeatCommandOnPaymentCompleted() {
        Order order = given(awaitingPayment());

        saga.handle(paymentCompleted(order.getId()));

        MessageEnvelope<?> command = written(Topics.INVENTORY_COMMANDS, order);
        assertThat(command.payload()).isEqualTo(new ConfirmSeatCommand(order.getId(), "evt-001", "A-12"));
    }

    @Test
    void sendsNothingForASecondPaymentCompleted() {
        Order marked = awaitingPayment();
        marked.markPaymentCompleted(EARLIER);
        Order order = given(marked);

        saga.handle(paymentCompleted(order.getId()));

        verifyNoInteractions(outbox);
        verify(orders, never()).saveAndFlush(any());
    }

    @Test
    void keepsTheFirstMarkOnASecondPaymentCompleted() {
        Order marked = awaitingPayment();
        marked.markPaymentCompleted(EARLIER);
        Order order = given(marked);

        saga.handle(paymentCompleted(order.getId()));

        assertThat(order.getPaymentCompletedAt()).isEqualTo(EARLIER);
    }

    @Test
    void sendsCancelPaymentCommandForACancelledOrder() {
        Order order = given(cancelled(CancelReason.PAYMENT_UNRESOLVED));

        saga.handle(paymentCompleted(order.getId()));

        MessageEnvelope<?> command = written(Topics.PAYMENT_COMMANDS, order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.CANCEL_PAYMENT_COMMAND);
            softly.assertThat(command.payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
        });
    }

    @Test
    void keepsTheCorrelationIdOfTheEventInTheCancelCommand() {
        Order order = given(cancelled(CancelReason.HOLD_EXPIRED));

        saga.handle(paymentCompleted(order.getId()));

        assertThat(written(Topics.PAYMENT_COMMANDS, order).correlationId()).isEqualTo(CORRELATION_ID);
    }

    @Test
    void changesNothingForACancelledOrder() {
        Order order = given(cancelled(CancelReason.PAYMENT_UNRESOLVED));

        saga.handle(paymentCompleted(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(CancelReason.PAYMENT_UNRESOLVED);
        });
        verify(orders, never()).saveAndFlush(any());
    }

    @ParameterizedTest
    @EnumSource(CancelReason.class)
    void refundsACancelledOrderWhateverTheReason(CancelReason reason) {
        Order order = given(cancelled(reason));

        saga.handle(paymentCompleted(order.getId()));

        assertThat(written(Topics.PAYMENT_COMMANDS, order).payload())
            .isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
    }

    @Test
    void refundsACancelledOrderThatWasPaid() {
        Order paid = awaitingPayment();
        paid.markPaymentCompleted(EARLIER);
        paid.cancel(CancelReason.SEAT_LOST);
        Order order = given(paid);

        saga.handle(paymentCompleted(order.getId()));

        assertThat(written(Topics.PAYMENT_COMMANDS, order).payload())
            .isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
    }

    @Test
    void logsPaymentCancelledAndChangesNothing() {
        Order order = given(awaitingPayment());

        saga.handle(paymentCancelled(order.getId()));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        verifyNoInteractions(outbox);
        verify(orders, never()).saveAndFlush(any());
    }

    @ParameterizedTest
    @EnumSource(OrderStatus.class)
    void acceptsPaymentCancelledInEveryState(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(paymentCancelled(order.getId()));

        assertThat(order.getStatus()).isEqualTo(status);
        verifyNoInteractions(outbox);
        verify(orders, never()).saveAndFlush(any());
    }

    @Test
    void throwsForPaymentCancelledOfAnUnknownOrder() {
        UUID unknown = UUID.randomUUID();
        when(orders.findById(unknown)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> saga.handle(paymentCancelled(unknown)))
            .isInstanceOf(UnknownOrderException.class)
            .hasMessage("Unknown order " + unknown);
    }

    private Order given(Order order) {
        when(orders.findById(order.getId())).thenReturn(Optional.of(order));
        return order;
    }

    private MessageEnvelope<?> written(String topic, Order order) {
        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox, times(1)).write(eq(topic), eq(order.getId().toString()), captor.capture());
        return captor.getValue();
    }

    private static Order pending() {
        return Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
    }

    private static Order awaitingPayment() {
        Order order = pending();
        order.awaitPayment(PRICE, NOW.plusSeconds(30));
        return order;
    }

    private static Order cancelled(CancelReason reason) {
        Order order = awaitingPayment();
        order.cancel(reason);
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

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId) {
        return envelope(MessageTypes.PAYMENT_COMPLETED, new PaymentCompleted(orderId, orderId, PRICE));
    }

    private static MessageEnvelope<PaymentCancelled> paymentCancelled(UUID orderId) {
        return envelope(MessageTypes.PAYMENT_CANCELLED,
            new PaymentCancelled(orderId, orderId, PaymentCancelled.REFUNDED));
    }

    private static <T> MessageEnvelope<T> envelope(String type, T payload) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, type, NOW, payload);
    }
}
