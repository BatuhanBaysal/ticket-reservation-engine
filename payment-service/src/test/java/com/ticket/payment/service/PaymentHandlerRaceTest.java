package com.ticket.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.domain.Payment;
import com.ticket.payment.messaging.inbox.InboxGuard;
import com.ticket.payment.messaging.outbox.OutboxWriter;
import com.ticket.payment.repository.PaymentRepository;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;

class PaymentHandlerRaceTest {

    private static final UUID REQUEST_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");
    private static final UUID ORDER_ID = UUID.fromString("c3e1f6a8-2b94-4d57-9a0e-6f8d1b7c4e23");
    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final InboxGuard inbox = mock(InboxGuard.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final PaymentHandler handler = new PaymentHandler(
        payments, outbox, new SimulatorProperties(SimulatorMode.SUCCESS), Clock.fixed(NOW, ZoneOffset.UTC));
    private final InboxProcessor processor =
        new InboxProcessor(inbox, new TransactionAttempts(transactionManager), handler);
    private final MessageEnvelope<ProcessPaymentCommand> command = new MessageEnvelope<>(
        UUID.fromString("0f8b2c36-5d0e-4c53-9b1a-7e2a5f4d9c10"), "c-1", MessageTypes.PROCESS_PAYMENT_COMMAND,
        NOW, new ProcessPaymentCommand(REQUEST_ID, ORDER_ID, AMOUNT));

    @BeforeEach
    void loseTheInsertRace() {
        Payment winner = Payment.charged(REQUEST_ID, ORDER_ID, AMOUNT, NOW);
        when(inbox.firstDelivery(any(), any())).thenReturn(true);
        when(payments.findByPaymentRequestId(REQUEST_ID)).thenReturn(Optional.empty(), Optional.of(winner));
        when(payments.saveAndFlush(any(Payment.class)))
            .thenThrow(new DataIntegrityViolationException("unique", new SQLException("duplicate key", "23505")));
    }

    @Test
    void findsTheWinnerInTheNewAttempt() {
        boolean handled = processor.process(command);

        assertThat(handled).isTrue();
        verify(payments, times(2)).findByPaymentRequestId(REQUEST_ID);
    }

    @Test
    void createsNoSecondPayment() {
        processor.process(command);

        verify(payments, times(1)).saveAndFlush(any(Payment.class));
    }

    @Test
    void publishesTheStoredResultOfTheWinnerOnce() {
        processor.process(command);

        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox, times(1)).write(
            org.mockito.ArgumentMatchers.eq(Topics.PAYMENT_EVENTS),
            org.mockito.ArgumentMatchers.eq(ORDER_ID.toString()),
            captor.capture());
        assertThat(captor.getValue().payload()).isEqualTo(new PaymentCompleted(REQUEST_ID, ORDER_ID, AMOUNT));
    }

    @Test
    void rollsTheLostAttemptBackAndCommitsTheNewOne() {
        processor.process(command);

        verify(transactionManager, times(1)).rollback(any());
        verify(transactionManager, times(1)).commit(any());
    }
}
