package com.ticket.order.controller;

import com.ticket.order.service.CreateOrderCommand;
import com.ticket.order.service.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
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

    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private static final String PROBLEM_JSON = MediaType.APPLICATION_PROBLEM_JSON_VALUE;

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @Operation(
        summary = "Create an order",
        description = "Creates a PENDING order and starts the saga. "
            + "The same Idempotency-Key with the same request returns the same order.")
    @ApiResponses({
        @ApiResponse(
            responseCode = "202",
            description = "The order was created, or the request was a repeat and the order exists already",
            headers = @Header(name = "Location", description = "The URL of the order", schema = @Schema(type = "string")),
            content = @Content(mediaType = JSON, schema = @Schema(implementation = OrderCreatedResponse.class))),
        @ApiResponse(
            responseCode = "400",
            description = "A header or the body is missing or invalid",
            content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ProblemDetail.class))),
        @ApiResponse(
            responseCode = "422",
            description = "The Idempotency-Key was used before with another request",
            content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping
    public ResponseEntity<OrderCreatedResponse> create(
        @Parameter(description = "Identifies the request. The same key with the same request returns the same order.")
        @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 64) String idempotencyKey,
        @Parameter(description = "The customer who orders the seat")
        @RequestHeader(CUSTOMER_ID) @NotBlank @Size(max = 64) String customerId,
        @Parameter(hidden = true) @RequestAttribute(CorrelationIdFilter.ATTRIBUTE) String correlationId,
        @Valid @RequestBody CreateOrderRequest request) {
        UUID orderId = orders.create(new CreateOrderCommand(
            idempotencyKey, customerId, request.eventId(), request.seatId(), correlationId));
        return ResponseEntity.accepted()
            .location(URI.create("/orders/" + orderId))
            .body(new OrderCreatedResponse(orderId));
    }

    @Operation(summary = "Read an order", description = "Returns the stored state of the order.")
    @ApiResponses({
        @ApiResponse(
            responseCode = "200",
            description = "The stored state of the order",
            content = @Content(mediaType = JSON, schema = @Schema(implementation = OrderResponse.class))),
        @ApiResponse(
            responseCode = "400",
            description = "The id is not a UUID",
            content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ProblemDetail.class))),
        @ApiResponse(
            responseCode = "404",
            description = "The order id is not known",
            content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/{id}")
    public OrderResponse get(@Parameter(description = "The id of the order") @PathVariable("id") UUID id) {
        return OrderResponse.from(orders.find(id));
    }
}
