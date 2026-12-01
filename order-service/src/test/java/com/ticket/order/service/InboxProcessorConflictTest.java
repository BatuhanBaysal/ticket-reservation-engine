package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.inventory.SeatConfirmed;
import com.ticket.order.domain.Order;
import com.ticket.order.messaging.inbox.InboxGuard;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;

class InboxProcessorConflictTest {

    private static final UUID ORDER_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");

    private final InboxGuard inbox = mock(InboxGuard.class);
    private final OrderEventHandler handler = mock(OrderEventHandler.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final InboxProcessor processor =
        new InboxProcessor(inbox, new TransactionAttempts(transactionManager), handler);
    private final MessageEnvelope<SeatConfirmed> event = new MessageEnvelope<>(
        UUID.fromString("0f8b2c36-5d0e-4c53-9b1a-7e2a5f4d9c10"), "c-1", MessageTypes.SEAT_CONFIRMED,
        Instant.parse("2026-12-01T10:15:30.123Z"), new SeatConfirmed(ORDER_ID, "evt-001", "A-12"));

    @BeforeEach
    void everyMessageIsNew() {
        when(inbox.firstDelivery(any(), any())).thenReturn(true);
    }

    @Test
    void retriesAfterAVersionConflict() {
        doThrow(conflict()).doNothing().when(handler).handle(any());

        boolean handled = processor.process(event);

        assertThat(handled).isTrue();
        verify(handler, times(2)).handle(event);
    }

    @Test
    void insertsTheInboxRowAgainInTheNewAttempt() {
        doThrow(conflict()).doNothing().when(handler).handle(any());

        processor.process(event);

        verify(inbox, times(2)).firstDelivery(event.messageId(), InboxProcessor.CONSUMER);
    }

    @Test
    void throwsOrderConflictExceptionAfterThreeConflicts() {
        doThrow(conflict()).when(handler).handle(any());

        assertThatThrownBy(() -> processor.process(event))
            .isInstanceOf(OrderConflictException.class);
    }

    @Test
    void triesThreeTimesBeforeGivingUp() {
        doThrow(conflict()).when(handler).handle(any());

        catchThrowable(() -> processor.process(event));

        verify(handler, times(3)).handle(event);
    }

    @Test
    void rollsEveryAttemptBackAndCommitsNothing() {
        doThrow(conflict()).when(handler).handle(any());

        catchThrowable(() -> processor.process(event));

        verify(transactionManager, times(3)).rollback(any());
        verify(transactionManager, never()).commit(any());
    }

    @Test
    void doesNotRetryOtherExceptions() {
        doThrow(new IllegalStateException("boom")).when(handler).handle(any());

        catchThrowable(() -> processor.process(event));

        verify(handler, times(1)).handle(event);
    }

    @Test
    void doesNotCallTheHandlerForARepeat() {
        when(inbox.firstDelivery(any(), any())).thenReturn(false);

        boolean handled = processor.process(event);

        assertThat(handled).isFalse();
        verify(handler, never()).handle(any());
    }

    private static ObjectOptimisticLockingFailureException conflict() {
        return new ObjectOptimisticLockingFailureException(Order.class, "order");
    }
}
