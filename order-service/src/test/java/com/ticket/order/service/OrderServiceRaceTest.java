package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.Topics;
import com.ticket.events.inventory.HoldSeatCommand;
import com.ticket.order.domain.Order;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;

class OrderServiceRaceTest {

    private final OrderRepository orders = mock(OrderRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final OrderService service = new OrderService(orders, outbox, transactionManager);
    private final CreateOrderCommand command =
        new CreateOrderCommand("key-1", "cust-1", "evt-001", "A-12", "c-7f3a91");

    @BeforeEach
    void savingReturnsTheOrder() {
        when(orders.saveAndFlush(any(Order.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void createsAnOrderForANewKey() {
        UUID id = service.create(command);

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orders).saveAndFlush(captor.capture());
        assertThat(id).isEqualTo(captor.getValue().getId());
    }

    @Test
    void writesTheHoldSeatCommandInTheSameTransaction() {
        UUID id = service.create(command);

        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox).write(eq(Topics.INVENTORY_COMMANDS), eq(id.toString()), captor.capture());
        assertThat(captor.getValue().payload()).isEqualTo(new HoldSeatCommand(id, "evt-001", "A-12"));
        verify(transactionManager).commit(any());
    }

    @Test
    void keepsTheCorrelationIdInTheCommand() {
        service.create(command);

        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(outbox).write(any(), any(), captor.capture());
        assertThat(captor.getValue().correlationId()).isEqualTo("c-7f3a91");
    }

    @Test
    void returnsTheExistingOrderForTheSameRequest() {
        Order existing = order("cust-1", "evt-001", "A-12");
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.of(existing));

        UUID id = service.create(command);

        assertThat(id).isEqualTo(existing.getId());
        verify(orders, never()).saveAndFlush(any());
    }

    @Test
    void writesNothingForTheSameRequest() {
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.of(order("cust-1", "evt-001", "A-12")));

        service.create(command);

        verifyNoInteractions(outbox);
    }

    @Test
    void throwsForTheSameKeyWithAnotherCustomer() {
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.of(order("cust-2", "evt-001", "A-12")));

        assertThatThrownBy(() -> service.create(command)).isInstanceOf(IdempotencyKeyReuseException.class);
    }

    @Test
    void throwsForTheSameKeyWithAnotherEvent() {
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.of(order("cust-1", "evt-002", "A-12")));

        assertThatThrownBy(() -> service.create(command)).isInstanceOf(IdempotencyKeyReuseException.class);
    }

    @Test
    void throwsForTheSameKeyWithAnotherSeat() {
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.of(order("cust-1", "evt-001", "B-1")));

        assertThatThrownBy(() -> service.create(command)).isInstanceOf(IdempotencyKeyReuseException.class);
    }

    @Test
    void returnsTheWinnerWhenTheInsertLosesTheRace() {
        Order winner = order("cust-1", "evt-001", "A-12");
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.empty(), Optional.of(winner));
        doThrow(new DataIntegrityViolationException("unique")).when(orders).saveAndFlush(any(Order.class));

        UUID id = service.create(command);

        assertThat(id).isEqualTo(winner.getId());
    }

    @Test
    void writesNothingWhenTheInsertLosesTheRace() {
        Order winner = order("cust-1", "evt-001", "A-12");
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.empty(), Optional.of(winner));
        doThrow(new DataIntegrityViolationException("unique")).when(orders).saveAndFlush(any(Order.class));

        service.create(command);

        verifyNoInteractions(outbox);
    }

    @Test
    void throwsWhenTheWinnerIsAnotherRequest() {
        Order winner = order("cust-2", "evt-001", "A-12");
        when(orders.findByIdempotencyKey("key-1")).thenReturn(Optional.empty(), Optional.of(winner));
        doThrow(new DataIntegrityViolationException("unique")).when(orders).saveAndFlush(any(Order.class));

        assertThatThrownBy(() -> service.create(command)).isInstanceOf(IdempotencyKeyReuseException.class);
    }

    @Test
    void rethrowsTheViolationWhenNoOrderHasTheKey() {
        doThrow(new DataIntegrityViolationException("other")).when(orders).saveAndFlush(any(Order.class));

        assertThatThrownBy(() -> service.create(command))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessage("other");
    }

    @Test
    void rollsTheInsertBackWhenTheOutboxWriteFails() {
        doThrow(new IllegalStateException("boom")).when(outbox).write(any(), any(), any());

        catchThrowable(() -> service.create(command));

        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
    }

    @Test
    void rejectsAMissingCommand() {
        assertThatThrownBy(() -> service.create(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("command");
    }

    private static Order order(String customerId, String eventId, String seatId) {
        return Order.pending("key-1", customerId, eventId, seatId);
    }
}
