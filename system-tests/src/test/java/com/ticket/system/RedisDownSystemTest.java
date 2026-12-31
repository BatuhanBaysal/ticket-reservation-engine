package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;

import com.ticket.system.Probe.Result;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisDownSystemTest {

    private static final int CAPACITY = 5;

    private final SystemStack stack = SystemStacks.of(SystemSettings.fast());
    private final GatewayCalls calls = new GatewayCalls(stack);

    @BeforeAll
    void lowerTheLimit() {
        stack.restart(Service.GATEWAY, Map.of(
            "gateway.rate-limit.replenish-rate", "1",
            "gateway.rate-limit.burst-capacity", String.valueOf(CAPACITY)));
    }

    @AfterEach
    void runRedisAgain() {
        stack.unpauseRedis();
    }

    @AfterAll
    void restoreTheLimit() {
        stack.unpauseRedis();
        stack.restart(Service.GATEWAY, Map.of(
            "gateway.rate-limit.replenish-rate", "1000",
            "gateway.rate-limit.burst-capacity", "2000"));
    }

    @Test
    void requestsOverTheLimitPassWhileRedisIsPaused() {
        stack.pauseRedis();
        String customer = "cust-" + UUID.randomUUID();

        for (int sent = 0; sent < CAPACITY + 3; sent++) {
            assertThat(calls.createOrder(customer).status()).isEqualTo(202);
        }

        assertThat(calls.ordersOf(customer)).isEqualTo(CAPACITY + 3L);
    }

    @Test
    void theAnswerShowsThatTheLimitIsNotApplied() {
        stack.pauseRedis();

        Result result = calls.get("/api/orders/" + UUID.randomUUID(), Map.of("X-Customer-Id", "cust-" + UUID.randomUUID()));

        assertSoftly(softly -> {
            softly.assertThat(result.status()).isEqualTo(404);
            softly.assertThat(result.header("X-RateLimit-Remaining")).isEqualTo("-1");
        });
    }

    @Test
    void theLimitWorksAgainAfterRedisRunsAgain() {
        stack.pauseRedis();
        calls.get("/api/orders/" + UUID.randomUUID(), Map.of("X-Customer-Id", "cust-" + UUID.randomUUID()));
        stack.unpauseRedis();

        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
            .until(() -> rejectedWithin(CAPACITY + 3));
    }

    private boolean rejectedWithin(int requests) {
        Map<String, String> headers = Map.of("X-Customer-Id", "cust-" + UUID.randomUUID());
        for (int sent = 0; sent < requests; sent++) {
            if (calls.get("/api/orders/" + UUID.randomUUID(), headers).status() == 429) {
                return true;
            }
        }
        return false;
    }
}
