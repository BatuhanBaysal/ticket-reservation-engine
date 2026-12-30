package com.ticket.system;

import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

final class OrderClient {

    private final SystemStack stack;
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper mapper = JsonMapper.builder().build();

    OrderClient(SystemStack stack) {
        this.stack = stack;
    }

    UUID create(String idempotencyKey, String customerId, String eventId, String seatId, String correlationId) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(stack.url(Service.GATEWAY) + "/api/orders"))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", idempotencyKey)
            .header("X-Customer-Id", customerId)
            .header("X-Correlation-Id", correlationId)
            .POST(HttpRequest.BodyPublishers.ofString(
                "{\"eventId\":\"" + eventId + "\",\"seatId\":\"" + seatId + "\"}"))
            .build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 202) {
            throw new IllegalStateException("POST /orders answered " + response.statusCode() + ": " + response.body());
        }
        return mapper.readValue(response.body(), Created.class).orderId();
    }

    OrderView read(UUID orderId) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(stack.url(Service.GATEWAY) + "/api/orders/" + orderId))
            .GET()
            .build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET /orders answered " + response.statusCode() + ": " + response.body());
        }
        return mapper.readValue(response.body(), OrderView.class);
    }

    OrderView awaitStatus(UUID orderId, String status, Duration timeout) {
        await().atMost(timeout).pollInterval(Duration.ofMillis(500))
            .until(() -> status.equals(read(orderId).status()));
        return read(orderId);
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("The request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the answer", e);
        }
    }

    record Created(UUID orderId) {
    }

    record OrderView(
        UUID orderId, String status, String cancelReason, String eventId, String seatId, BigDecimal amount) {
    }
}
