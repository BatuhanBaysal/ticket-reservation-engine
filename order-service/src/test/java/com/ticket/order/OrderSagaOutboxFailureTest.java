package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import com.ticket.order.service.InboxProcessor;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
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
class OrderSagaOutboxFailureTest {

    @MockitoBean
    private OutboxWriter outbox;

    @Autowired
    private InboxProcessor processor;

    @Autowired
    private OrderRepository orders;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void emptyTheTablesAndBreakTheWriter() {
        jdbc.sql("DELETE FROM processed_message").update();
        jdbc.sql("DELETE FROM orders").update();
        doThrow(new IllegalStateException("boom")).when(outbox).write(any(), any(), any());
    }

    @Test
    void throwsTheFailureOfTheOutboxWrite() {
        Order order = orders.saveAndFlush(Order.pending("key-1", "cust-1", "evt-001", "A-12"));
        MessageEnvelope<SeatHeld> message = seatHeld(order.getId());

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");
    }

    @Test
    void rollsTheOrderAndTheInboxRowBackWhenTheOutboxWriteFails() {
        Order order = orders.saveAndFlush(Order.pending("key-1", "cust-1", "evt-001", "A-12"));
        MessageEnvelope<SeatHeld> message = seatHeld(order.getId());
        catchThrowable(() -> processor.process(message));

        Order read = orders.findById(order.getId()).orElseThrow();
        Long inboxRows = jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(read.getVersion()).isZero();
            softly.assertThat(inboxRows).isZero();
        });
    }

    private static MessageEnvelope<SeatHeld> seatHeld(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-test", MessageTypes.SEAT_HELD,
            Instant.parse("2026-12-02T10:15:30.123Z"),
            new SeatHeld(orderId, "evt-001", "A-12", new BigDecimal("49.9000"),
                Instant.parse("2026-12-02T10:25:30.123Z")));
    }
}
