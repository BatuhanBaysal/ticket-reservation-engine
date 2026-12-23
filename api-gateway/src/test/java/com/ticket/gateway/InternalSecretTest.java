package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

class InternalSecretTest extends GatewayTest {

    private static final String HEADER = "X-Internal-Secret";

    @Test
    void addsTheSecretToTheDownstreamRequestOfAGet() {
        client.get().uri("/api/orders/1").exchange().expectStatus().isOk();

        assertThat(STUB.last().header(HEADER)).isEqualTo(SECRET);
    }

    @Test
    void addsTheSecretToTheDownstreamRequestOfAPost() {
        STUB.reply(202, Map.of(), "");

        client.post().uri("/api/orders").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"eventId\":\"evt-demo\",\"seatId\":\"A-1\"}")
            .exchange().expectStatus().isAccepted();

        assertThat(STUB.last().header(HEADER)).isEqualTo(SECRET);
    }

    @Test
    void replacesASecretOfTheClient() {
        client.get().uri("/api/orders/1").header(HEADER, "forged").exchange().expectStatus().isOk();

        assertThat(STUB.last().headers().get("x-internal-secret")).containsExactly(SECRET);
    }

    @Test
    void replacesASecretWithAnotherCaseOfTheName() {
        client.get().uri("/api/orders/1").header("x-internal-secret", "forged").exchange().expectStatus().isOk();

        assertThat(STUB.last().headers().get("x-internal-secret")).containsExactly(SECRET);
    }

    @Test
    void sendsOneValueWhenTheClientSendsTwo() {
        client.get().uri("/api/orders/1").header(HEADER, "first", "second").exchange().expectStatus().isOk();

        assertThat(STUB.last().headers().get("x-internal-secret")).hasSize(1).containsExactly(SECRET);
    }

    @Test
    void addsTheSecretToEveryRequest() {
        client.get().uri("/api/orders/1").exchange().expectStatus().isOk();
        client.get().uri("/api/orders/2").exchange().expectStatus().isOk();
        client.get().uri("/api/orders/3").exchange().expectStatus().isOk();

        assertThat(STUB.count()).isEqualTo(3);
        assertThat(STUB.last().header(HEADER)).isEqualTo(SECRET);
    }

    @Test
    void doesNotSendTheSecretToTheClient() {
        HttpHeaders answer = client.get().uri("/api/orders/1").exchange().expectStatus().isOk()
            .expectBody().returnResult().getResponseHeaders();

        assertThat(answer.containsHeader(HEADER)).isFalse();
    }

    @Test
    void doesNotAddTheSecretToTheAnswerOfAPathWithoutARoute() {
        HttpHeaders answer = client.get().uri("/unknown").exchange().expectStatus().isNotFound()
            .expectBody().returnResult().getResponseHeaders();

        assertThat(answer.containsHeader(HEADER)).isFalse();
    }
}
