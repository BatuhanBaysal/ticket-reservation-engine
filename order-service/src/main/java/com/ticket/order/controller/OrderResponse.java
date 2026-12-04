package com.ticket.order.controller;

import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import java.math.BigDecimal;
import java.util.UUID;

public record OrderResponse(
    UUID orderId,
    OrderStatus status,
    CancelReason cancelReason,
    String eventId,
    String seatId,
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
