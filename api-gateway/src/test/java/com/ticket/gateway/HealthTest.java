package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HealthTest extends GatewayTest {

    @Test
    void healthIsUp() {
        String body = client.get().uri("/actuator/health").exchange().expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).contains("\"status\":\"UP\"");
    }

    @Test
    void healthShowsNoDetails() {
        String body = client.get().uri("/actuator/health").exchange().expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).doesNotContain("components");
    }

    @Test
    void healthDoesNotCallTheDownstream() {
        client.get().uri("/actuator/health").exchange().expectStatus().isOk();

        assertThat(STUB.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/info", "/actuator/env", "/actuator/metrics", "/actuator/gateway/routes"})
    void exposesNoOtherEndpoint(String path) {
        client.get().uri(path).exchange().expectStatus().isNotFound();
    }
}
