package com.ticket.gateway;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

class LocationRewriteTest extends GatewayTest {

    private static final String ORDER_ID = "5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55";

    @Test
    void pointsTheLocationHeaderToTheGatewayPath() {
        STUB.reply(202, Map.of("Location", "/orders/" + ORDER_ID), "");

        post().exchange().expectStatus().isAccepted()
            .expectHeader().valueEquals("Location", "/api/orders/" + ORDER_ID);
    }

    @Test
    void leavesALocationOfAnotherPathAlone() {
        STUB.reply(202, Map.of("Location", "/other/orders/" + ORDER_ID), "");

        post().exchange().expectStatus().isAccepted()
            .expectHeader().valueEquals("Location", "/other/orders/" + ORDER_ID);
    }

    @Test
    void leavesAnAnswerWithoutALocationAlone() {
        STUB.reply(202, Map.of(), "");

        post().exchange().expectStatus().isAccepted().expectHeader().doesNotExist("Location");
    }

    @Test
    void leavesTheOtherHeadersAlone() {
        STUB.reply(202, Map.of("Location", "/orders/" + ORDER_ID, "X-Test", "value"), "");

        post().exchange().expectStatus().isAccepted().expectHeader().valueEquals("X-Test", "value");
    }

    private WebTestClient.RequestHeadersSpec<?> post() {
        return client.post().uri("/api/orders")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", "demo-1")
            .header("X-Customer-Id", "customer-1")
            .bodyValue("{\"eventId\":\"evt-demo\",\"seatId\":\"A-1\"}");
    }
}
