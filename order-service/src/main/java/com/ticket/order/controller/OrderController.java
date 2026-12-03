package com.ticket.order.controller;

import com.ticket.order.service.CreateOrderCommand;
import com.ticket.order.service.OrderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/orders")
public class OrderController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String CUSTOMER_ID = "X-Customer-Id";
    static final String CORRELATION_ID = "X-Correlation-Id";

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    public ResponseEntity<OrderCreatedResponse> create(
        @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 64) String idempotencyKey,
        @RequestHeader(CUSTOMER_ID) @NotBlank @Size(max = 64) String customerId,
        @RequestHeader(value = CORRELATION_ID, required = false) String correlationId,
        @Valid @RequestBody CreateOrderRequest request) {
        UUID orderId = orders.create(new CreateOrderCommand(
            idempotencyKey, customerId, request.eventId(), request.seatId(), CorrelationIds.resolve(correlationId)));
        return ResponseEntity.accepted()
            .location(URI.create("/orders/" + orderId))
            .body(new OrderCreatedResponse(orderId));
    }
}
