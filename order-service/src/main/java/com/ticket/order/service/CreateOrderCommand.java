package com.ticket.order.service;

import com.ticket.events.Require;

public record CreateOrderCommand(
    String idempotencyKey,
    String customerId,
    String eventId,
    String seatId,
    String correlationId) {

    public CreateOrderCommand {
        Require.notBlank(idempotencyKey, "idempotencyKey");
        Require.notBlank(customerId, "customerId");
        Require.notBlank(eventId, "eventId");
        Require.notBlank(seatId, "seatId");
        Require.notBlank(correlationId, "correlationId");
    }
}
