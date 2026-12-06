package com.ticket.order.controller;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateOrderRequest(
    @NotBlank @Size(max = 64) @Schema(description = "The event of the seat") String eventId,
    @NotBlank @Size(max = 64) @Schema(description = "The seat to order") String seatId) {
}
