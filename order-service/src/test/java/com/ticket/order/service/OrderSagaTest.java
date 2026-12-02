package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ConfirmSeatCommand;
import com.ticket.events.inventory.HoldSeatCommand;
import com.ticket.events.inventory.ReleaseSeatCommand;
import com.ticket.events.inventory.SeatConfirmFailed;
import com.ticket.events.inventory.SeatConfirmed;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.events.inventory.SeatHoldExpired;
import com.ticket.events.inventory.SeatHoldRejected;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

class OrderSagaTest {

    private static final UUID UNKNOWN_ORDER_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");
    private static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");
    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final String CORRELATION_ID = "c-7f3a91";

    private final OrderRepository orders = mock(OrderRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final OrderSaga saga = new OrderSaga(orders, outbox, Clock.fixed(NOW, ZoneOffset.UTC));

    static Stream<Arguments> handledEvents() {
        return Stream.of(
            Arguments.of(Named.of("SeatHeld", seatHeld(UNKNOWN_ORDER_ID))),
            Arguments.of(Named.of("SeatHoldRejected", seatHoldRejected(UNKNOWN_ORDER_ID))),
            Arguments.of(Named.of("PaymentCompleted", paymentCompleted(UNKNOWN_ORDER_ID))),
            Arguments.of(Named.of("PaymentDeclined", paymentDeclined(UNKNOWN_ORDER_ID))),
            Arguments.of(Named.of("SeatConfirmed", seatConfirmed(UNKNOWN_ORDER_ID))));
    }

    static Stream<Arguments> unhandledPayloads() {
        return Stream.of(
            Arguments.of(Named.of("SeatConfirmFailed", envelope(MessageTypes.SEAT_CONFIRM_FAILED,
                new SeatConfirmFailed(UNKNOWN_ORDER_ID, "evt-001", "A-12", SeatConfirmFailed.SEAT_TAKEN)))),
            Arguments.of(Named.of("SeatHoldExpired", envelope(MessageTypes.SEAT_HOLD_EXPIRED,
                new SeatHoldExpired(UNKNOWN_ORDER_ID, "evt-001", "A-12")))),
            Arguments.of(Named.of("PaymentCancelled", envelope(MessageTypes.PAYMENT_CANCELLED,
                new PaymentCancelled(UNKNOWN_ORDER_ID, UNKNOWN_ORDER_ID, PaymentCancelled.REFUNDED)))),
            Arguments.of(Named.of("HoldSeatCommand", envelope(MessageTypes.HOLD_SEAT_COMMAND,
                new HoldSeatCommand(UNKNOWN_ORDER_ID, "evt-001", "A-12")))));
    }

    @Test
    void movesAPendingOrderToAwaitingPaymentOnSeatHeld() {
        Order order = given(pending());

        saga.handle(seatHeld(order.getId()));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
    }

    @Test
    void usesThePriceAsTheAmountOnSeatHeld() {
        Order order = given(pending());

        saga.handle(seatHeld(order.getId()));

        assertThat(order.getAmount()).isEqualByComparingTo("49.9000");
    }

    @Test
    void setsThePaymentDeadlineThirtySecondsAhead() {
        Order order = given(pending());

        saga.handle(seatHeld(order.getId()));

        assertThat(order.getPaymentDeadline()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void startsTheFirstPaymentAttemptOnSeatHeld() {
        Order order = given(pending());

        saga.handle(seatHeld(order.getId()));

        assertThat(order.getPaymentAttempts()).isEqualTo(1);
    }

    @Test
    void savesTheOrderOnSeatHeld() {
        Order order = given(pending());

        saga.handle(seatHeld(order.getId()));

        verify(orders).saveAndFlush(order);
    }

    @Test
    void sendsProcessPaymentCommandOnSeatHeld() {
        Order order = given(pending());

        saga.handle(seatHeld(order.getId()));

        MessageEnvelope<?> command = sentTo(Topics.PAYMENT_COMMANDS, order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.PROCESS_PAYMENT_COMMAND);
            softly.assertThat(command.payload())
                .isEqualTo(new ProcessPaymentCommand(order.getId(), order.getId(), PRICE));
        });
    }

    @Test
    void keepsTheCorrelationIdOfSeatHeldInTheCommand() {
        Order order = given(pending());

        saga.handle(seatHeld(order.getId()));

        assertThat(sentTo(Topics.PAYMENT_COMMANDS, order).correlationId()).isEqualTo(CORRELATION_ID);
    }

    @Test
    void cancelsAPendingOrderOnSeatHoldRejected() {
        Order order = given(pending());

        saga.handle(seatHoldRejected(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(CancelReason.SEAT_UNAVAILABLE);
        });
    }

    @Test
    void writesNoCommandOnSeatHoldRejected() {
        Order order = given(pending());

        saga.handle(seatHoldRejected(order.getId()));

        verifyNoInteractions(outbox);
    }

    @Test
    void sendsConfirmSeatCommandOnPaymentCompleted() {
        Order order = given(awaitingPayment());

        saga.handle(paymentCompleted(order.getId()));

        MessageEnvelope<?> command = sentTo(Topics.INVENTORY_COMMANDS, order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.CONFIRM_SEAT_COMMAND);
            softly.assertThat(command.payload())
                .isEqualTo(new ConfirmSeatCommand(order.getId(), "evt-001", "A-12"));
        });
    }

    @Test
    void keepsTheCorrelationIdOfPaymentCompletedInTheCommand() {
        Order order = given(awaitingPayment());

        saga.handle(paymentCompleted(order.getId()));

        assertThat(sentTo(Topics.INVENTORY_COMMANDS, order).correlationId()).isEqualTo(CORRELATION_ID);
    }

    @Test
    void keepsTheOrderAwaitingPaymentOnPaymentCompleted() {
        Order order = given(awaitingPayment());

        saga.handle(paymentCompleted(order.getId()));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
    }

    @Test
    void cancelsTheOrderOnPaymentDeclined() {
        Order order = given(awaitingPayment());

        saga.handle(paymentDeclined(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(CancelReason.PAYMENT_DECLINED);
        });
    }

    @Test
    void sendsReleaseSeatCommandOnPaymentDeclined() {
        Order order = given(awaitingPayment());

        saga.handle(paymentDeclined(order.getId()));

        MessageEnvelope<?> command = sentTo(Topics.INVENTORY_COMMANDS, order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.RELEASE_SEAT_COMMAND);
            softly.assertThat(command.payload())
                .isEqualTo(new ReleaseSeatCommand(order.getId(), "evt-001", "A-12"));
        });
    }

    @Test
    void keepsTheCorrelationIdOfPaymentDeclinedInTheCommand() {
        Order order = given(awaitingPayment());

        saga.handle(paymentDeclined(order.getId()));

        assertThat(sentTo(Topics.INVENTORY_COMMANDS, order).correlationId()).isEqualTo(CORRELATION_ID);
    }

    @Test
    void confirmsTheOrderOnSeatConfirmed() {
        Order order = given(awaitingPayment());

        saga.handle(seatConfirmed(order.getId()));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void writesNoCommandOnSeatConfirmed() {
        Order order = given(awaitingPayment());

        saga.handle(seatConfirmed(order.getId()));

        verifyNoInteractions(outbox);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"AWAITING_PAYMENT", "CONFIRMED", "CANCELLED"})
    void ignoresSeatHeldUnlessTheOrderIsPending(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(seatHeld(order.getId()));

        assertIgnored(order, status);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"AWAITING_PAYMENT", "CONFIRMED", "CANCELLED"})
    void ignoresSeatHoldRejectedUnlessTheOrderIsPending(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(seatHoldRejected(order.getId()));

        assertIgnored(order, status);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void ignoresPaymentCompletedUnlessTheOrderAwaitsPayment(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(paymentCompleted(order.getId()));

        assertIgnored(order, status);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void ignoresPaymentDeclinedUnlessTheOrderAwaitsPayment(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(paymentDeclined(order.getId()));

        assertIgnored(order, status);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "CONFIRMED", "CANCELLED"})
    void ignoresSeatConfirmedUnlessTheOrderAwaitsPayment(OrderStatus status) {
        Order order = given(inState(status));

        saga.handle(seatConfirmed(order.getId()));

        assertIgnored(order, status);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("handledEvents")
    void throwsForAnUnknownOrder(MessageEnvelope<?> envelope) {
        assertThatThrownBy(() -> saga.handle(envelope))
            .isInstanceOf(UnknownOrderException.class)
            .hasMessage("Unknown order " + UNKNOWN_ORDER_ID);
        verifyNoInteractions(outbox);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unhandledPayloads")
    void throwsForAPayloadItDoesNotHandle(MessageEnvelope<?> envelope) {
        assertThatThrownBy(() -> saga.handle(envelope))
            .isInstanceOf(UnsupportedMessageException.class)
            .hasMessageContaining(envelope.type());
        verifyNoInteractions(orders, outbox);
    }

    @Test
    void rejectsAMissingEnvelope() {
        assertThatThrownBy(() -> saga.handle(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("envelope");
    }

    private Order given(Order order) {
        when(orders.findById(order.getId())).thenReturn(Optional.of(order));
        return order;
    }

    private MessageEnvelope<?> sentTo(String topic, Order order) {
        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox).write(eq(topic), eq(order.getId().toString()), captor.capture());
        return captor.getValue();
    }

    private void assertIgnored(Order order, OrderStatus before) {
        assertSoftly(softly -> softly.assertThat(order.getStatus()).isEqualTo(before));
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

    private static MessageEnvelope<SeatHeld> seatHeld(UUID orderId) {
        return envelope(MessageTypes.SEAT_HELD,
            new SeatHeld(orderId, "evt-001", "A-12", PRICE, NOW.plusSeconds(600)));
    }

    private static MessageEnvelope<SeatHoldRejected> seatHoldRejected(UUID orderId) {
        return envelope(MessageTypes.SEAT_HOLD_REJECTED,
            new SeatHoldRejected(orderId, "evt-001", "A-12", SeatHoldRejected.SEAT_UNAVAILABLE));
    }

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId) {
        return envelope(MessageTypes.PAYMENT_COMPLETED, new PaymentCompleted(orderId, orderId, PRICE));
    }

    private static MessageEnvelope<PaymentDeclined> paymentDeclined(UUID orderId) {
        return envelope(MessageTypes.PAYMENT_DECLINED, new PaymentDeclined(orderId, orderId, "CARD_DECLINED"));
    }

    private static MessageEnvelope<SeatConfirmed> seatConfirmed(UUID orderId) {
        return envelope(MessageTypes.SEAT_CONFIRMED, new SeatConfirmed(orderId, "evt-001", "A-12"));
    }

    private static <T> MessageEnvelope<T> envelope(String type, T payload) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, type, NOW, payload);
    }
}
