package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

class UnknownPathTest extends GatewayTest {

    @ParameterizedTest
    @ValueSource(strings = {"/unknown", "/api", "/api/seats", "/orders", "/orders/1"})
    void answers404ForAPathWithoutARoute(String path) {
        client.get().uri(path).exchange().expectStatus().isNotFound();
    }

    @Test
    void doesNotCallTheDownstreamForAPathWithoutARoute() {
        STUB.reply(200, Map.of(), "");

        client.get().uri("/unknown").exchange().expectStatus().isNotFound();

        assertThat(STUB.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELETE", "PUT", "PATCH"})
    void answers404ForAMethodThatTheRouteDoesNotAllow(String method) {
        client.method(HttpMethod.valueOf(method)).uri("/api/orders/1").exchange().expectStatus().isNotFound();

        assertThat(STUB.count()).isZero();
    }
}
