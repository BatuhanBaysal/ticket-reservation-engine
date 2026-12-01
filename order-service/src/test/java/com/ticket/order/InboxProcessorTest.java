package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.inventory.SeatConfirmed;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.repository.OrderRepository;
import com.ticket.order.service.InboxProcessor;
import com.ticket.order.service.OrderEventHandler;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class InboxProcessorTest {

    private static final UUID ORDER_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");
    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant DEADLINE = Instant.parse("2026-12-01T10:15:30Z");

    @MockitoBean
    private OrderEventHandler handler;

    @Autowired
    private InboxProcessor processor;

    @Autowired
    private OrderRepository orders;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void emptyTheTables() {
        jdbc.sql("DELETE FROM processed_message").update();
        jdbc.sql("DELETE FROM orders").update();
    }

    @Test
    void runsTheHandlerForANewMessage() {
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);

        processor.process(message);

        verify(handler).handle(message);
    }

    @Test
    void returnsTrueForANewMessage() {
        boolean handled = processor.process(seatConfirmed(ORDER_ID));

        assertThat(handled).isTrue();
    }

    @Test
    void returnsFalseForARepeat() {
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);
        processor.process(message);

        boolean handled = processor.process(message);

        assertThat(handled).isFalse();
    }

    @Test
    void runsTheHandlerOnceForTheSameMessageTwice() {
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);
        processor.process(message);

        processor.process(message);

        verify(handler, times(1)).handle(message);
    }

    @Test
    void storesOneInboxRowForARepeatedMessage() {
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);
        processor.process(message);

        processor.process(message);

        assertThat(inboxRows()).isEqualTo(1L);
    }

    @Test
    void runsTheHandlerForTwoMessagesWithTheSameContent() {
        processor.process(seatConfirmed(ORDER_ID));

        processor.process(seatConfirmed(ORDER_ID));

        verify(handler, times(2)).handle(any());
    }

    @Test
    void takesTheInboxRowBackWhenTheHandlerFails() {
        doThrow(new IllegalStateException("boom")).when(handler).handle(any());
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);
        catchThrowable(() -> processor.process(message));

        Long rows = inboxRows();

        assertThat(rows).isZero();
    }

    @Test
    void passesTheFailureOfTheHandlerOn() {
        doThrow(new IllegalStateException("boom")).when(handler).handle(any());
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");
    }

    @Test
    void runsTheHandlerWhenAFailedMessageIsDeliveredAgain() {
        doThrow(new IllegalStateException("boom")).doNothing().when(handler).handle(any());
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);
        catchThrowable(() -> processor.process(message));

        boolean handled = processor.process(message);

        assertThat(handled).isTrue();
    }

    @Test
    void rejectsAMissingEnvelope() {
        assertThatThrownBy(() -> processor.process(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("envelope");
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void handlingTheSameMessageAtTheSameMomentRunsTheHandlerOnce() {
        doNothing().when(handler).handle(any());
        MessageEnvelope<SeatConfirmed> message = seatConfirmed(ORDER_ID);
        Callable<Boolean> process = () -> processor.process(message);

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(process, process));

        assertThat(results).containsExactlyInAnyOrder(true, false);
        verify(handler, times(1)).handle(message);
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoMessagesForOneOrderAtTheSameMomentChangeTheOrderOnce() {
        UUID orderId = orders.saveAndFlush(Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12"))
            .getId();
        doAnswer(invocation -> {
            Order order = orders.findById(orderId).orElseThrow();
            if (order.getStatus() == OrderStatus.PENDING) {
                order.awaitPayment(AMOUNT, DEADLINE);
                orders.saveAndFlush(order);
            }
            return null;
        }).when(handler).handle(any());
        Callable<Boolean> seatHeld = () -> processor.process(seatHeld(orderId));
        Callable<Boolean> seatConfirmed = () -> processor.process(seatConfirmed(orderId));

        ConcurrentRunner.runTogether(List.of(seatHeld, seatConfirmed));

        Order order = orders.findById(orderId).orElseThrow();
        assertSoftly(softly -> {
            softly.assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(order.getVersion()).isEqualTo(1L);
            softly.assertThat(inboxRows()).isEqualTo(2L);
        });
    }

    private Long inboxRows() {
        return jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();
    }

    private static MessageEnvelope<SeatConfirmed> seatConfirmed(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-1", MessageTypes.SEAT_CONFIRMED,
            Instant.parse("2026-12-01T10:15:30.123Z"), new SeatConfirmed(orderId, "evt-001", "A-12"));
    }

    private static MessageEnvelope<SeatHeld> seatHeld(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-1", MessageTypes.SEAT_HELD,
            Instant.parse("2026-12-01T10:15:30.123Z"),
            new SeatHeld(orderId, "evt-001", "A-12", AMOUNT, Instant.parse("2026-12-01T10:25:30.123Z")));
    }
}
