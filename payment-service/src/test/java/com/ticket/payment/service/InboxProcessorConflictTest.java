package com.ticket.payment.service;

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
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.domain.Payment;
import com.ticket.payment.messaging.inbox.InboxGuard;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;

class InboxProcessorConflictTest {

    private static final UUID REQUEST_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");

    private final InboxGuard inbox = mock(InboxGuard.class);
    private final PaymentCommandHandler handler = mock(PaymentCommandHandler.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final InboxProcessor processor =
        new InboxProcessor(inbox, new TransactionAttempts(transactionManager), handler);
    private final MessageEnvelope<ProcessPaymentCommand> command = new MessageEnvelope<>(
        UUID.fromString("0f8b2c36-5d0e-4c53-9b1a-7e2a5f4d9c10"), "c-1", MessageTypes.PROCESS_PAYMENT_COMMAND,
        Instant.parse("2026-12-10T10:15:30.123Z"),
        new ProcessPaymentCommand(REQUEST_ID, REQUEST_ID, new BigDecimal("49.90")));

    @BeforeEach
    void everyMessageIsNew() {
        when(inbox.firstDelivery(any(), any())).thenReturn(true);
    }

    @Test
    void retriesAfterAVersionConflict() {
        doThrow(versionConflict()).doNothing().when(handler).handle(any());

        boolean handled = processor.process(command);

        assertThat(handled).isTrue();
        verify(handler, times(2)).handle(command);
    }

    @Test
    void retriesAfterAUniqueKeyConflict() {
        doThrow(uniqueKeyConflict()).doNothing().when(handler).handle(any());

        boolean handled = processor.process(command);

        assertThat(handled).isTrue();
        verify(handler, times(2)).handle(command);
    }

    @Test
    void insertsTheInboxRowAgainInTheNewAttempt() {
        doThrow(versionConflict()).doNothing().when(handler).handle(any());

        processor.process(command);

        verify(inbox, times(2)).firstDelivery(command.messageId(), InboxProcessor.CONSUMER);
    }

    @Test
    void throwsPaymentConflictExceptionAfterThreeConflicts() {
        doThrow(versionConflict()).when(handler).handle(any());

        assertThatThrownBy(() -> processor.process(command))
            .isInstanceOf(PaymentConflictException.class);
    }

    @Test
    void triesThreeTimesBeforeGivingUp() {
        doThrow(versionConflict()).when(handler).handle(any());

        catchThrowable(() -> processor.process(command));

        verify(handler, times(3)).handle(command);
    }

    @Test
    void rollsEveryAttemptBackAndCommitsNothing() {
        doThrow(versionConflict()).when(handler).handle(any());

        catchThrowable(() -> processor.process(command));

        verify(transactionManager, times(3)).rollback(any());
        verify(transactionManager, never()).commit(any());
    }

    @Test
    void doesNotRetryOtherExceptions() {
        doThrow(new IllegalStateException("boom")).when(handler).handle(any());

        catchThrowable(() -> processor.process(command));

        verify(handler, times(1)).handle(command);
    }

    @Test
    void doesNotCallTheHandlerForARepeat() {
        when(inbox.firstDelivery(any(), any())).thenReturn(false);

        boolean handled = processor.process(command);

        assertThat(handled).isFalse();
        verify(handler, never()).handle(any());
    }

    private static ObjectOptimisticLockingFailureException versionConflict() {
        return new ObjectOptimisticLockingFailureException(Payment.class, "payment");
    }

    private static DataIntegrityViolationException uniqueKeyConflict() {
        return new DataIntegrityViolationException("unique", new SQLException("duplicate key", "23505"));
    }
}
