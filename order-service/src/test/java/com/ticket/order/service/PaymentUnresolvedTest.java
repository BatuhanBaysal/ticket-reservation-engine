package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ReleaseSeatCommand;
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
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;

class PaymentUnresolvedTest {

    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");
    private static final BigDecimal PRICE = new BigDecimal("49.9000");

    private final OrderRepository orders = mock(OrderRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final PaymentRetry retry = new PaymentRetry(
        orders,
        outbox,
        new TransactionAttempts(transactionManager),
        new PaymentRetryProperties(true, Duration.ofSeconds(5), Duration.ofSeconds(30)),
        Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void cancelsAnOrderWithThreeAttemptsPastItsDeadline() {
        Order order = listed(exhausted());

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isEqualTo(1);
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(order.getCancelReason()).isEqualTo(CancelReason.PAYMENT_UNRESOLVED);
        });
    }

    @Test
    void savesTheOrder() {
        Order order = listed(exhausted());

        retry.cancelUnresolvedOrders();

        verify(orders).saveAndFlush(order);
    }

    @Test
    void writesTheReleaseSeatCommandToInventory() {
        Order order = listed(exhausted());

        retry.cancelUnresolvedOrders();

        MessageEnvelope<?> command = written(Topics.INVENTORY_COMMANDS, order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.RELEASE_SEAT_COMMAND);
            softly.assertThat(command.payload())
                .isEqualTo(new ReleaseSeatCommand(order.getId(), "evt-001", "A-12"));
        });
    }

    @Test
    void writesTheCancelPaymentCommandToPayment() {
        Order order = listed(exhausted());

        retry.cancelUnresolvedOrders();

        MessageEnvelope<?> command = written(Topics.PAYMENT_COMMANDS, order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.CANCEL_PAYMENT_COMMAND);
            softly.assertThat(command.payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
        });
    }

    @Test
    void writesBothCommandsInTheSameTransaction() {
        listed(exhausted());

        retry.cancelUnresolvedOrders();

        verify(outbox, times(2)).write(any(), any(), any());
        verify(transactionManager, times(1)).commit(any());
    }

    @Test
    void usesOneNewCorrelationIdForBothCommands() {
        Order order = listed(exhausted());

        retry.cancelUnresolvedOrders();

        String release = written(Topics.INVENTORY_COMMANDS, order).correlationId();
        String cancel = written(Topics.PAYMENT_COMMANDS, order).correlationId();
        assertSoftly(softly -> {
            softly.assertThat(release).isEqualTo(cancel);
            softly.assertThat(UUID.fromString(release)).isNotNull();
        });
    }

    @Test
    void queriesWithTheClockAndTheLimits() {
        listed();

        retry.cancelUnresolvedOrders();

        verify(orders).findIdsOverdueAndExhausted(NOW, 3, 50);
    }

    @Test
    void skipsAnOrderWithFewerThanThreeAttempts() {
        Order order = listed(order(2, NOW.minusSeconds(5)));

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAPaidOrder() {
        Order paid = exhausted();
        paid.markPaymentCompleted(NOW.minusSeconds(5));
        listed(paid);

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAnOrderBeforeItsDeadline() {
        listed(order(3, NOW.plusSeconds(20)));

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAConfirmedOrder() {
        Order confirmed = exhausted();
        confirmed.confirm();
        listed(confirmed);

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsACancelledOrder() {
        Order cancelledOrder = exhausted();
        cancelledOrder.cancel(CancelReason.HOLD_EXPIRED);
        listed(cancelledOrder);

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAnOrderThatWasDeleted() {
        UUID orderId = UUID.randomUUID();
        when(orders.findIdsOverdueAndExhausted(any(), anyInt(), anyInt())).thenReturn(List.of(orderId));
        when(orders.findById(orderId)).thenReturn(Optional.empty());

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
    }

    @Test
    void cancelsNothingWhenThereIsNoCandidate() {
        listed();

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void cancelsAfterAConflictWhenTheOrderIsStillUnresolved() {
        Order lost = exhausted();
        Order reloaded = exhausted();
        when(orders.findIdsOverdueAndExhausted(any(), anyInt(), anyInt())).thenReturn(List.of(lost.getId()));
        when(orders.findById(lost.getId())).thenReturn(Optional.of(lost), Optional.of(reloaded));
        when(orders.saveAndFlush(lost)).thenThrow(conflict());
        when(orders.saveAndFlush(reloaded)).thenReturn(reloaded);

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isEqualTo(1);
            softly.assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        });
        written(Topics.PAYMENT_COMMANDS, reloaded);
    }

    @Test
    void leavesAPaidOrderAloneAfterAConflict() {
        Order lost = exhausted();
        Order paid = exhausted();
        paid.markPaymentCompleted(NOW.minusSeconds(1));
        when(orders.findIdsOverdueAndExhausted(any(), anyInt(), anyInt())).thenReturn(List.of(lost.getId()));
        when(orders.findById(lost.getId())).thenReturn(Optional.of(lost), Optional.of(paid));
        when(orders.saveAndFlush(lost)).thenThrow(conflict());

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verify(outbox, never()).write(any(), any(), any());
    }

    @Test
    void doesNotCancelAfterAConflictWhenTheOrderIsCancelledAlready() {
        Order lost = exhausted();
        Order alreadyCancelled = exhausted();
        alreadyCancelled.cancel(CancelReason.PAYMENT_UNRESOLVED);
        when(orders.findIdsOverdueAndExhausted(any(), anyInt(), anyInt())).thenReturn(List.of(lost.getId()));
        when(orders.findById(lost.getId())).thenReturn(Optional.of(lost), Optional.of(alreadyCancelled));
        when(orders.saveAndFlush(lost)).thenThrow(conflict());

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verify(outbox, never()).write(any(), any(), any());
    }

    @Test
    void continuesWithTheNextOrderWhenOneFails() {
        Order failing = exhausted();
        Order next = exhausted();
        listed(failing, next);
        when(orders.saveAndFlush(failing)).thenThrow(new IllegalStateException("boom"));

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isEqualTo(1);
        written(Topics.PAYMENT_COMMANDS, next);
    }

    @Test
    void rollsBothCommandsBackWhenTheSecondWriteFails() {
        listed(exhausted());
        doNothing().doThrow(new IllegalStateException("boom")).when(outbox).write(any(), any(), any());

        int cancelled = retry.cancelUnresolvedOrders();

        assertThat(cancelled).isZero();
        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
    }

    @Test
    void removesTheCorrelationIdFromTheLoggingContext() {
        listed(exhausted());

        retry.cancelUnresolvedOrders();

        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void cancelsEachOrderInATransactionOfItsOwn() {
        listed(exhausted(), exhausted());

        retry.cancelUnresolvedOrders();

        verify(transactionManager, times(2)).getTransaction(any());
        verify(transactionManager, times(2)).commit(any());
    }

    private Order listed(Order... candidates) {
        for (Order candidate : candidates) {
            when(orders.findById(candidate.getId())).thenReturn(Optional.of(candidate));
        }
        List<UUID> ids = Arrays.stream(candidates).map(Order::getId).toList();
        when(orders.findIdsOverdueAndExhausted(any(), anyInt(), anyInt())).thenReturn(ids);
        return candidates.length == 0 ? null : candidates[0];
    }

    private MessageEnvelope<?> written(String topic, Order order) {
        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox).write(eq(topic), eq(order.getId().toString()), captor.capture());
        return captor.getValue();
    }

    private static Order exhausted() {
        return order(3, NOW.minusSeconds(5));
    }

    private static Order order(int attempts, Instant deadline) {
        Order order = Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
        order.awaitPayment(PRICE, deadline);
        for (int attempt = 2; attempt <= attempts; attempt++) {
            order.retryPayment(deadline);
        }
        return order;
    }

    private static ObjectOptimisticLockingFailureException conflict() {
        return new ObjectOptimisticLockingFailureException(Order.class, "order");
    }
}
