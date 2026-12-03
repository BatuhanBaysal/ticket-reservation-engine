package com.ticket.order.controller;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateOrderRequest(
    @NotBlank @Size(max = 64) String eventId,
    @NotBlank @Size(max = 64) String seatId) {
}
