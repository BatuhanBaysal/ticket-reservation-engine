package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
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
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;

class PaymentRetryTest {

    private static final Instant NOW = Instant.parse("2026-12-15T10:00:00Z");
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
    void retriesAnOrderPastItsDeadline() {
        Order order = listed(due(1));

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isEqualTo(1);
        assertThat(order.getPaymentAttempts()).isEqualTo(2);
    }

    @Test
    void setsTheDeadlineOneTimeoutAhead() {
        Order order = listed(due(1));

        retry.retryOverdueOrders();

        assertThat(order.getPaymentDeadline()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void sendsTheSameProcessPaymentCommand() {
        Order order = listed(due(1));

        retry.retryOverdueOrders();

        MessageEnvelope<?> command = written(order);
        assertSoftly(softly -> {
            softly.assertThat(command.type()).isEqualTo(MessageTypes.PROCESS_PAYMENT_COMMAND);
            softly.assertThat(command.payload())
                .isEqualTo(new ProcessPaymentCommand(order.getId(), order.getId(), PRICE));
        });
    }

    @Test
    void usesANewCorrelationId() {
        Order order = listed(due(1));

        retry.retryOverdueOrders();

        String correlationId = written(order).correlationId();
        assertThat(UUID.fromString(correlationId)).isNotNull();
    }

    @Test
    void usesADifferentCorrelationIdForEachOrder() {
        Order first = due(1);
        Order second = due(1);
        listed(first, second);

        retry.retryOverdueOrders();

        assertThat(written(first).correlationId()).isNotEqualTo(written(second).correlationId());
    }

    @Test
    void savesTheOrder() {
        Order order = listed(due(1));

        retry.retryOverdueOrders();

        verify(orders).saveAndFlush(order);
    }

    @Test
    void givesTheThirdAttempt() {
        Order order = listed(due(2));

        retry.retryOverdueOrders();

        assertThat(order.getPaymentAttempts()).isEqualTo(3);
    }

    @Test
    void queriesWithTheClockAndTheLimits() {
        listed();

        retry.retryOverdueOrders();

        verify(orders).findIdsOverdueForPaymentRetry(NOW, 3, 50);
    }

    @Test
    void skipsAnOrderThatAnotherRunRetriedAlready() {
        Order order = due(2);
        order.retryPayment(NOW.plusSeconds(20));
        listed(order);

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAPaidOrder() {
        Order order = due(1);
        order.markPaymentCompleted(NOW.minusSeconds(5));
        listed(order);

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAConfirmedOrder() {
        Order order = due(1);
        order.confirm();
        listed(order);

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsACancelledOrder() {
        Order order = due(1);
        order.cancel(CancelReason.HOLD_EXPIRED);
        listed(order);

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAnOrderWithThreeAttempts() {
        Order order = listed(due(3));

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void skipsAnOrderThatWasDeleted() {
        UUID orderId = UUID.randomUUID();
        when(orders.findIdsOverdueForPaymentRetry(any(), anyInt(), anyInt())).thenReturn(List.of(orderId));
        when(orders.findById(orderId)).thenReturn(Optional.empty());

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
    }

    @Test
    void retriesNothingWhenThereIsNoCandidate() {
        listed();

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verifyNoInteractions(outbox);
    }

    @Test
    void retriesAfterAConflictWhenTheOrderIsStillDue() {
        Order lost = due(1);
        Order reloaded = due(1);
        when(orders.findIdsOverdueForPaymentRetry(any(), anyInt(), anyInt())).thenReturn(List.of(lost.getId()));
        when(orders.findById(lost.getId())).thenReturn(Optional.of(lost), Optional.of(reloaded));
        when(orders.saveAndFlush(lost)).thenThrow(conflict());
        when(orders.saveAndFlush(reloaded)).thenReturn(reloaded);

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isEqualTo(1);
            softly.assertThat(reloaded.getPaymentAttempts()).isEqualTo(2);
        });
        written(reloaded);
    }

    @Test
    void doesNotRetryAfterAConflictWhenAnotherRunRetriedTheOrder() {
        Order order = due(1);
        listed(order);
        when(orders.saveAndFlush(order)).thenThrow(conflict());

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verify(outbox, never()).write(any(), any(), any());
    }

    @Test
    void leavesAPaidOrderAloneAfterAConflict() {
        Order lost = due(1);
        Order paid = due(1);
        paid.markPaymentCompleted(NOW.minusSeconds(1));
        when(orders.findIdsOverdueForPaymentRetry(any(), anyInt(), anyInt())).thenReturn(List.of(lost.getId()));
        when(orders.findById(lost.getId())).thenReturn(Optional.of(lost), Optional.of(paid));
        when(orders.saveAndFlush(lost)).thenThrow(conflict());

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verify(outbox, never()).write(any(), any(), any());
    }

    @Test
    void continuesWithTheNextOrderWhenOneFails() {
        Order failing = due(1);
        Order next = due(1);
        listed(failing, next);
        when(orders.saveAndFlush(failing)).thenThrow(new IllegalStateException("boom"));

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isEqualTo(1);
        written(next);
    }

    @Test
    void rollsTheAttemptBackWhenTheOutboxWriteFails() {
        listed(due(1));
        doThrow(new IllegalStateException("boom")).when(outbox).write(any(), any(), any());

        int retried = retry.retryOverdueOrders();

        assertThat(retried).isZero();
        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
    }

    @Test
    void removesTheCorrelationIdFromTheLoggingContext() {
        listed(due(1));

        retry.retryOverdueOrders();

        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void retriesEachOrderInATransactionOfItsOwn() {
        listed(due(1), due(1));

        retry.retryOverdueOrders();

        verify(transactionManager, times(2)).getTransaction(any());
        verify(transactionManager, times(2)).commit(any());
    }

    private Order listed(Order... candidates) {
        for (Order candidate : candidates) {
            when(orders.findById(candidate.getId())).thenReturn(Optional.of(candidate));
        }
        List<UUID> ids = java.util.Arrays.stream(candidates).map(Order::getId).toList();
        when(orders.findIdsOverdueForPaymentRetry(any(), anyInt(), anyInt())).thenReturn(ids);
        return candidates.length == 0 ? null : candidates[0];
    }

    private MessageEnvelope<?> written(Order order) {
        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox).write(eq(Topics.PAYMENT_COMMANDS), eq(order.getId().toString()), captor.capture());
        return captor.getValue();
    }

    private static Order due(int attempts) {
        Order order = Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
        order.awaitPayment(PRICE, NOW.minusSeconds(30));
        for (int attempt = 2; attempt <= attempts; attempt++) {
            order.retryPayment(NOW.minusSeconds(10));
        }
        return order;
    }

    private static ObjectOptimisticLockingFailureException conflict() {
        return new ObjectOptimisticLockingFailureException(Order.class, "order");
    }
}
