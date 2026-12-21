package com.ticket.gateway;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class GatewayTest {

    static final StubDownstream STUB = StubDownstream.shared();

    @Value("${local.server.port}")
    private int port;

    WebTestClient client;

    @DynamicPropertySource
    static void target(DynamicPropertyRegistry registry) {
        registry.add("gateway.routes.order.uri", STUB::uri);
    }

    @BeforeEach
    void connect() {
        STUB.reset();
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
    }
}
