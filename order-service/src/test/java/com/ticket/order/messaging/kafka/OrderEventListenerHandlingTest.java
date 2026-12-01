package com.ticket.order.messaging.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ticket.events.InvalidMessageException;
import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.order.service.InboxProcessor;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.MDC;
import org.springframework.kafka.support.Acknowledgment;

class OrderEventListenerHandlingTest {

    private static final UUID ORDER_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");

    private final MessageCodec codec = new MessageCodec();
    private final InboxProcessor processor = mock(InboxProcessor.class);
    private final Acknowledgment acknowledgment = mock(Acknowledgment.class);
    private final OrderEventListener listener = new OrderEventListener(codec, processor);
    private final MessageEnvelope<SeatHeld> inventoryEvent = new MessageEnvelope<>(
        UUID.fromString("0f8b2c36-5d0e-4c53-9b1a-7e2a5f4d9c10"), "c-7f3a91", MessageTypes.SEAT_HELD,
        Instant.parse("2026-12-01T10:15:30.123Z"),
        new SeatHeld(ORDER_ID, "evt-001", "A-12", new BigDecimal("49.90"), Instant.parse("2026-12-01T10:25:30.123Z")));
    private final MessageEnvelope<PaymentCompleted> paymentEvent = new MessageEnvelope<>(
        UUID.fromString("9a4c1e72-3b58-4d0f-a6e1-8c27d5b3f401"), "c-7f3a92", MessageTypes.PAYMENT_COMPLETED,
        Instant.parse("2026-12-01T10:15:31.123Z"),
        new PaymentCompleted(ORDER_ID, ORDER_ID, new BigDecimal("49.90")));

    @Test
    void passesTheDecodedInventoryEventToTheProcessor() {
        listener.onInventoryEvent(record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent)), acknowledgment);

        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(processor).process(captor.capture());
        assertThat(captor.getValue()).isEqualTo(inventoryEvent);
    }

    @Test
    void passesTheDecodedPaymentEventToTheProcessor() {
        listener.onPaymentEvent(record(Topics.PAYMENT_EVENTS, codec.toJson(paymentEvent)), acknowledgment);

        ArgumentCaptor<MessageEnvelope<?>> captor = ArgumentCaptor.captor();
        verify(processor).process(captor.capture());
        assertThat(captor.getValue()).isEqualTo(paymentEvent);
    }

    @Test
    void acknowledgesAfterTheProcessorReturns() {
        when(processor.process(any())).thenReturn(true);

        listener.onInventoryEvent(record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent)), acknowledgment);

        InOrder inOrder = inOrder(processor, acknowledgment);
        inOrder.verify(processor).process(any());
        inOrder.verify(acknowledgment).acknowledge();
    }

    @Test
    void acknowledgesARepeatedMessage() {
        when(processor.process(any())).thenReturn(false);

        listener.onInventoryEvent(record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent)), acknowledgment);

        verify(acknowledgment).acknowledge();
    }

    @Test
    void doesNotAcknowledgeWhenTheProcessorFails() {
        doThrow(new IllegalStateException("boom")).when(processor).process(any());

        catchThrowable(() -> listener.onInventoryEvent(
            record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent)), acknowledgment));

        verify(acknowledgment, never()).acknowledge();
    }

    @Test
    void passesTheFailureOfTheProcessorOn() {
        doThrow(new IllegalStateException("boom")).when(processor).process(any());
        ConsumerRecord<String, String> record = record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent));

        assertThatThrownBy(() -> listener.onInventoryEvent(record, acknowledgment))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");
    }

    @Test
    void rejectsAnInvalidMessage() {
        ConsumerRecord<String, String> record = record(Topics.INVENTORY_EVENTS, "this is not json");

        assertThatThrownBy(() -> listener.onInventoryEvent(record, acknowledgment))
            .isInstanceOf(InvalidMessageException.class);
    }

    @Test
    void doesNotCallTheProcessorForAnInvalidMessage() {
        ConsumerRecord<String, String> record = record(Topics.PAYMENT_EVENTS, "this is not json");

        catchThrowable(() -> listener.onPaymentEvent(record, acknowledgment));

        verify(processor, never()).process(any());
    }

    @Test
    void doesNotAcknowledgeAnInvalidMessage() {
        ConsumerRecord<String, String> record = record(Topics.PAYMENT_EVENTS, "this is not json");

        catchThrowable(() -> listener.onPaymentEvent(record, acknowledgment));

        verify(acknowledgment, never()).acknowledge();
    }

    @Test
    void rejectsARecordWithoutAValue() {
        ConsumerRecord<String, String> record = record(Topics.INVENTORY_EVENTS, null);

        assertThatThrownBy(() -> listener.onInventoryEvent(record, acknowledgment))
            .isInstanceOf(InvalidMessageException.class)
            .hasMessage("The record has no value");
    }

    @Test
    void putsTheCorrelationIdInTheLoggingContextWhileTheProcessorRuns() {
        AtomicReference<String> seen = new AtomicReference<>();
        doAnswer(invocation -> {
            seen.set(MDC.get("correlationId"));
            return true;
        }).when(processor).process(any());

        listener.onInventoryEvent(record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent)), acknowledgment);

        assertThat(seen.get()).isEqualTo("c-7f3a91");
    }

    @Test
    void removesTheCorrelationIdAfterTheProcessorReturns() {
        listener.onInventoryEvent(record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent)), acknowledgment);

        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void removesTheCorrelationIdWhenTheProcessorFails() {
        doThrow(new IllegalStateException("boom")).when(processor).process(any());

        catchThrowable(() -> listener.onInventoryEvent(
            record(Topics.INVENTORY_EVENTS, codec.toJson(inventoryEvent)), acknowledgment));

        assertThat(MDC.get("correlationId")).isNull();
    }

    private static ConsumerRecord<String, String> record(String topic, String value) {
        return new ConsumerRecord<>(topic, 0, 5L, ORDER_ID.toString(), value);
    }
}
