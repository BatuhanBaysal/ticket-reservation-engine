package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;

class RouteConfigurationTest extends GatewayTest {

    @Autowired
    private RouteLocator routes;

    @Test
    void hasOneRoute() {
        List<Route> all = routes.getRoutes().collectList().block();

        assertThat(all).hasSize(1);
    }

    @Test
    void routesToTheConfiguredUri() {
        Route route = routes.getRoutes().blockFirst();

        assertThat(route.getId()).isEqualTo("order-api");
        assertThat(route.getUri()).hasToString(STUB.uri());
    }
}
