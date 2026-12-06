package com.ticket.order.controller;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;

public record OrderCreatedResponse(
    @Schema(description = "The id of the new order, or of the order that the same request created before")
    UUID orderId) {
}
