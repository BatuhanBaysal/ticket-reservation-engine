package com.ticket.order.controller;

import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.UUID;

public record OrderResponse(
    @Schema(description = "The id of the order") UUID orderId,
    @Schema(description = "The state of the order") OrderStatus status,
    @Schema(description = "Why the order was cancelled. Null unless the order is cancelled.", nullable = true)
    CancelReason cancelReason,
    @Schema(description = "The event of the seat") String eventId,
    @Schema(description = "The seat of the order") String seatId,
    @Schema(description = "The price. Null until the order awaits payment.", nullable = true)
    BigDecimal amount) {

    public static OrderResponse from(Order order) {
        return new OrderResponse(
            order.getId(),
            order.getStatus(),
            order.getCancelReason(),
            order.getEventId(),
            order.getSeatId(),
            order.getAmount());
    }
}
