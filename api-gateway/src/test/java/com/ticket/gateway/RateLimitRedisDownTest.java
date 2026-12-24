package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class RateLimitRedisDownTest extends RateLimitGatewayTest {

    @Test
    void letsRequestsPassWhileRedisIsPaused() {
        pauseRedis();
        String customer = "customer-" + UUID.randomUUID();

        for (int sent = 0; sent < BURST + 2; sent++) {
            assertThat(statusOf(orderOf(customer))).isEqualTo(200);
        }
    }

    @Test
    void showsMinusOneRemainingWhileRedisIsPaused() {
        pauseRedis();

        HttpHeaders headers = orderOf("customer-" + UUID.randomUUID()).exchange().expectStatus().isOk()
            .expectBody().returnResult().getResponseHeaders();

        assertThat(headers.getFirst("X-RateLimit-Remaining")).isEqualTo("-1");
    }

    @Test
    void logsAWarningWhileRedisIsPaused() {
        pauseRedis();

        try (LogCapture logs = LogCapture.of("com.ticket.gateway")) {
            orderOf("customer-" + UUID.randomUUID()).exchange().expectStatus().isOk();

            assertThat(logs.startingWith("The rate limit is not applied")).isNotEmpty();
        }
    }

    @Test
    void limitsAgainAfterRedisRunsAgain() {
        pauseRedis();
        orderOf("customer-" + UUID.randomUUID()).exchange().expectStatus().isOk();
        REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();

        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).until(() -> {
            String fresh = "customer-" + UUID.randomUUID();
            return sendUntilRejected(() -> orderOf(fresh), 25).rejected();
        });
    }
}
