package com.ticket.order.controller;

import com.ticket.order.service.CreateOrderCommand;
import com.ticket.order.service.OrderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/orders")
public class OrderController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String CUSTOMER_ID = "X-Customer-Id";

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    public ResponseEntity<OrderCreatedResponse> create(
        @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 64) String idempotencyKey,
        @RequestHeader(CUSTOMER_ID) @NotBlank @Size(max = 64) String customerId,
        @RequestAttribute(CorrelationIdFilter.ATTRIBUTE) String correlationId,
        @Valid @RequestBody CreateOrderRequest request) {
        UUID orderId = orders.create(new CreateOrderCommand(
            idempotencyKey, customerId, request.eventId(), request.seatId(), correlationId));
        return ResponseEntity.accepted()
            .location(URI.create("/orders/" + orderId))
            .body(new OrderCreatedResponse(orderId));
    }

    @GetMapping("/{id}")
    public OrderResponse get(@PathVariable("id") UUID id) {
        return OrderResponse.from(orders.find(id));
    }
}
