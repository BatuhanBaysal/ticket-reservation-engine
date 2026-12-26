package com.ticket.gateway;

import java.io.IOException;
import java.time.Duration;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "gateway.rate-limit.enabled=true",
        "gateway.rate-limit.replenish-rate=1",
        "gateway.rate-limit.burst-capacity=10",
        "gateway.rate-limit.warning-interval=100ms"})
@ActiveProfiles("test")
abstract class RateLimitGatewayTest {

    static final int BURST = 10;
    static final String SECRET = "test-secret";
    static final StubDownstream STUB = StubDownstream.shared();
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
        .withExposedPorts(6379)
        .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1));

    static {
        REDIS.start();
    }

    @Value("${local.server.port}")
    private int port;

    WebTestClient client;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("gateway.routes.order.uri", STUB::uri);
        registry.add("gateway.internal-secret", () -> SECRET);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @BeforeEach
    void connect() throws IOException, InterruptedException {
        runRedisAgain();
        Container.ExecResult flushed = REDIS.execInContainer("redis-cli", "FLUSHALL");
        if (flushed.getExitCode() != 0) {
            throw new IllegalStateException("Redis was not flushed: " + flushed.getStderr());
        }
        STUB.reset();
        client = WebTestClient.bindToServer()
            .baseUrl("http://127.0.0.1:" + port)
            .responseTimeout(Duration.ofSeconds(30))
            .build();
    }

    @AfterEach
    void unpauseRedis() {
        runRedisAgain();
    }

    int statusOf(WebTestClient.RequestHeadersSpec<?> request) {
        return request.exchange().expectBody().returnResult().getStatus().value();
    }

    Burst sendUntilRejected(Supplier<WebTestClient.RequestHeadersSpec<?>> request, int max) {
        long start = System.nanoTime();
        int accepted = 0;
        for (int sent = 0; sent < max; sent++) {
            if (statusOf(request.get()) == 429) {
                return new Burst(accepted, true, millisSince(start));
            }
            accepted++;
        }
        return new Burst(accepted, false, millisSince(start));
    }

    WebTestClient.RequestHeadersSpec<?> orderOf(String customer) {
        return client.get().uri("/api/orders/1").header("X-Customer-Id", customer);
    }

    static void pauseRedis() {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
    }

    private static void runRedisAgain() {
        Boolean paused = REDIS.getDockerClient()
            .inspectContainerCmd(REDIS.getContainerId())
            .exec()
            .getState()
            .getPaused();
        if (Boolean.TRUE.equals(paused)) {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
    }

    private static long millisSince(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    record Burst(int accepted, boolean rejected, long millis) {

        int mostAllowed() {
            return BURST + (int) (millis / 1000) + 1;
        }
    }
}
