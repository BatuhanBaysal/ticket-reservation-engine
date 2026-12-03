package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CreateOrderCommandTest {

    @Test
    void rejectsABlankIdempotencyKey() {
        assertThatThrownBy(() -> new CreateOrderCommand(" ", "cust-1", "evt-001", "A-12", "c-1"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("idempotencyKey must not be blank");
    }

    @Test
    void rejectsABlankCustomerId() {
        assertThatThrownBy(() -> new CreateOrderCommand("key-1", " ", "evt-001", "A-12", "c-1"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("customerId must not be blank");
    }

    @Test
    void rejectsABlankEventId() {
        assertThatThrownBy(() -> new CreateOrderCommand("key-1", "cust-1", " ", "A-12", "c-1"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("eventId must not be blank");
    }

    @Test
    void rejectsABlankSeatId() {
        assertThatThrownBy(() -> new CreateOrderCommand("key-1", "cust-1", "evt-001", " ", "c-1"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("seatId must not be blank");
    }

    @Test
    void rejectsABlankCorrelationId() {
        assertThatThrownBy(() -> new CreateOrderCommand("key-1", "cust-1", "evt-001", "A-12", " "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("correlationId must not be blank");
    }

    @Test
    void rejectsAMissingIdempotencyKey() {
        assertThatThrownBy(() -> new CreateOrderCommand(null, "cust-1", "evt-001", "A-12", "c-1"))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("idempotencyKey");
    }
}
