package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.gateway.StubDownstream.Received;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

class OrderRouteTest extends GatewayTest {

    private static final String ORDER_ID = "5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55";
    private static final String BODY = "{\"eventId\":\"evt-demo\",\"seatId\":\"A-1\"}";

    @Test
    void forwardsAPostToTheOrdersPath() {
        STUB.reply(202, Map.of(), "");

        post().exchange().expectStatus().isAccepted();

        Received request = STUB.last();
        assertSoftly(softly -> {
            softly.assertThat(request.method()).isEqualTo("POST");
            softly.assertThat(request.path()).isEqualTo("/orders");
        });
    }

    @Test
    void forwardsTheBodyOfAPost() {
        STUB.reply(202, Map.of(), "");

        post().exchange().expectStatus().isAccepted();

        assertThat(STUB.last().body()).isEqualTo(BODY);
    }

    @Test
    void forwardsTheIdempotencyKeyAndTheCustomerId() {
        STUB.reply(202, Map.of(), "");

        post().exchange().expectStatus().isAccepted();

        Received request = STUB.last();
        assertSoftly(softly -> {
            softly.assertThat(request.header("Idempotency-Key")).isEqualTo("demo-1");
            softly.assertThat(request.header("X-Customer-Id")).isEqualTo("customer-1");
        });
    }

    @Test
    void forwardsTheContentType() {
        STUB.reply(202, Map.of(), "");

        post().exchange().expectStatus().isAccepted();

        assertThat(STUB.last().header("Content-Type")).startsWith("application/json");
    }

    @Test
    void forwardsAGetToTheOrderPath() {
        STUB.reply(200, Map.of(), "{\"orderId\":\"" + ORDER_ID + "\"}");

        client.get().uri("/api/orders/" + ORDER_ID).exchange().expectStatus().isOk();

        Received request = STUB.last();
        assertSoftly(softly -> {
            softly.assertThat(request.method()).isEqualTo("GET");
            softly.assertThat(request.path()).isEqualTo("/orders/" + ORDER_ID);
        });
    }

    @Test
    void forwardsTheQueryString() {
        STUB.reply(200, Map.of(), "");

        client.get().uri("/api/orders/" + ORDER_ID + "?view=short").exchange().expectStatus().isOk();

        assertThat(STUB.last().query()).isEqualTo("view=short");
    }

    @Test
    void sendsEachRequestOnce() {
        STUB.reply(202, Map.of(), "");

        post().exchange().expectStatus().isAccepted();

        assertThat(STUB.count()).isEqualTo(1);
    }

    @Test
    void returnsTheStatusOfTheDownstreamAnswer() {
        STUB.reply(202, Map.of(), "");

        post().exchange().expectStatus().isEqualTo(202);
    }

    @Test
    void returnsTheBodyOfTheDownstreamAnswer() {
        String answer = "{\"orderId\":\"" + ORDER_ID + "\"}";
        STUB.reply(202, Map.of("Content-Type", "application/json"), answer);

        String body = post().exchange().expectStatus().isAccepted()
            .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).isEqualTo(answer);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 422, 500})
    void returnsTheStatusAndTheBodyOfADownstreamError(int status) {
        String problem = "{\"status\":" + status + "}";
        STUB.reply(status, Map.of("Content-Type", "application/problem+json"), problem);

        String body = post().exchange().expectStatus().isEqualTo(status)
            .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).isEqualTo(problem);
    }

    @Test
    void forwardsTheHeadersOfTheAnswer() {
        STUB.reply(202, Map.of("X-Test", "value"), "");

        post().exchange().expectStatus().isAccepted().expectHeader().valueEquals("X-Test", "value");
    }

    private WebTestClient.RequestHeadersSpec<?> post() {
        return client.post().uri("/api/orders")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", "demo-1")
            .header("X-Customer-Id", "customer-1")
            .bodyValue(BODY);
    }
}
