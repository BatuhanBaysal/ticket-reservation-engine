package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

class RateLimitTest extends RateLimitGatewayTest {

    private static final int MAX = 40;

    @Test
    void letsAtLeastTheBurstCapacityPass() {
        String customer = customer();

        Burst burst = sendUntilRejected(() -> orderOf(customer), MAX);

        assertThat(burst.accepted()).isGreaterThanOrEqualTo(BURST);
    }

    @Test
    void letsNoMoreThanTheBurstCapacityAndTheRefillPass() {
        String customer = customer();

        Burst burst = sendUntilRejected(() -> orderOf(customer), MAX);

        assertThat(burst.accepted()).isLessThanOrEqualTo(burst.mostAllowed());
    }

    @Test
    void rejectsARequestOverTheLimit() {
        String customer = customer();

        Burst burst = sendUntilRejected(() -> orderOf(customer), MAX);

        assertThat(burst.rejected()).isTrue();
    }

    @Test
    void doesNotCallTheDownstreamForARejectedRequest() {
        String customer = customer();

        Burst burst = sendUntilRejected(() -> orderOf(customer), MAX);

        assertThat(STUB.count()).isEqualTo(burst.accepted());
    }

    @Test
    void anotherCustomerIsNotAffected() {
        String first = customer();
        sendUntilRejected(() -> orderOf(first), MAX);

        int status = statusOf(orderOf(customer()));

        assertThat(status).isEqualTo(200);
    }

    @Test
    void passesAgainAfterTheRefill() {
        String customer = customer();
        sendUntilRejected(() -> orderOf(customer), MAX);

        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500))
            .until(() -> statusOf(orderOf(customer)) == 200);
    }

    @Test
    void usesTheAddressWhenTheHeaderIsMissing() {
        Burst burst = sendUntilRejected(() -> client.get().uri("/api/orders/1"), MAX);

        assertSoftly(softly -> {
            softly.assertThat(burst.rejected()).isTrue();
            softly.assertThat(burst.accepted()).isBetween(BURST, burst.mostAllowed());
        });
    }

    @Test
    void usesTheAddressWhenTheHeaderIsBlank() {
        sendUntilRejected(() -> orderOf(""), MAX);

        int status = statusOf(client.get().uri("/api/orders/1"));

        assertThat(status).isEqualTo(429);
    }

    @Test
    void usesTheAddressWhenTheHeaderIsTooLong() {
        Burst burst = sendUntilRejected(() -> orderOf("x".repeat(64) + UUID.randomUUID()), MAX);

        assertSoftly(softly -> {
            softly.assertThat(burst.rejected()).isTrue();
            softly.assertThat(statusOf(client.get().uri("/api/orders/1"))).isEqualTo(429);
        });
    }

    @Test
    void limitsACustomerByTheHeaderNotByTheAddress() {
        String customer = customer();
        sendUntilRejected(() -> orderOf(customer), MAX);

        int status = statusOf(client.get().uri("/api/orders/1"));

        assertThat(status).isEqualTo(200);
    }

    @Test
    void limitsAGetAndAPostTogether() {
        String customer = customer();
        int[] sent = {0};

        Burst burst = sendUntilRejected(() -> {
            sent[0]++;
            if (sent[0] % 2 == 0) {
                return client.post().uri("/api/orders")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Customer-Id", customer)
                    .bodyValue("{\"eventId\":\"evt-demo\",\"seatId\":\"A-1\"}");
            }
            return orderOf(customer);
        }, MAX);

        assertSoftly(softly -> {
            softly.assertThat(burst.rejected()).isTrue();
            softly.assertThat(burst.accepted()).isBetween(BURST, burst.mostAllowed());
        });
    }

    @Test
    void answers429WithTheProblemFormat() {
        String customer = customer();
        sendUntilRejected(() -> orderOf(customer), MAX);

        var result = orderOf(customer).exchange().expectStatus().isEqualTo(429)
            .expectBody(String.class).returnResult();

        assertSoftly(softly -> {
            softly.assertThat(result.getResponseHeaders().getContentType().toString())
                .startsWith("application/problem+json");
            softly.assertThat(result.getResponseBody()).contains("\"type\":\"about:blank\"");
            softly.assertThat(result.getResponseBody()).contains("\"title\":\"Too Many Requests\"");
            softly.assertThat(result.getResponseBody()).contains("\"status\":429");
            softly.assertThat(result.getResponseBody()).contains("\"detail\":");
            softly.assertThat(result.getResponseBody()).contains("\"instance\":\"/api/orders/1\"");
        });
    }

    @Test
    void answers429WithTheHeadersOfTheRateLimiter() {
        String customer = customer();
        sendUntilRejected(() -> orderOf(customer), MAX);

        HttpHeaders headers = orderOf(customer).exchange().expectStatus().isEqualTo(429)
            .expectBody().returnResult().getResponseHeaders();

        assertSoftly(softly -> {
            softly.assertThat(headers.getFirst("X-RateLimit-Remaining")).isEqualTo("0");
            softly.assertThat(headers.getFirst("X-RateLimit-Burst-Capacity")).isEqualTo("10");
            softly.assertThat(headers.getFirst("X-RateLimit-Replenish-Rate")).isEqualTo("1");
            softly.assertThat(headers.getFirst("X-RateLimit-Requested-Tokens")).isEqualTo("1");
        });
    }

    @Test
    void allowedAnswersCarryTheHeaders() {
        HttpHeaders headers = orderOf(customer()).exchange().expectStatus().isOk()
            .expectBody().returnResult().getResponseHeaders();

        assertSoftly(softly -> {
            softly.assertThat(headers.getFirst("X-RateLimit-Remaining")).isEqualTo("9");
            softly.assertThat(headers.getFirst("X-RateLimit-Burst-Capacity")).isEqualTo("10");
            softly.assertThat(headers.getFirst("X-RateLimit-Replenish-Rate")).isEqualTo("1");
        });
    }

    @Test
    void answers429WithTheCorrelationId() {
        String customer = customer();
        sendUntilRejected(() -> orderOf(customer), MAX);

        HttpHeaders headers = orderOf(customer).header("X-Correlation-Id", "limit-id-1").exchange()
            .expectStatus().isEqualTo(429).expectBody().returnResult().getResponseHeaders();

        assertThat(headers.getFirst("X-Correlation-Id")).isEqualTo("limit-id-1");
    }

    @Test
    void doesNotLimitTheHealthEndpoint() {
        for (int sent = 0; sent < 30; sent++) {
            assertThat(statusOf(client.get().uri("/actuator/health"))).isEqualTo(200);
        }
    }

    @Test
    void doesNotLimitAPathWithoutARoute() {
        for (int sent = 0; sent < 30; sent++) {
            assertThat(statusOf(client.get().uri("/unknown"))).isEqualTo(404);
        }
    }

    @Test
    void theLogLineShows429() {
        String customer = customer();
        sendUntilRejected(() -> orderOf(customer), MAX);

        try (LogCapture logs = LogCapture.of("com.ticket.gateway")) {
            orderOf(customer).exchange().expectStatus().isEqualTo(429);

            ILoggingEvent event = logs.startingWith("GET /api/orders/1 429").get(0);
            assertThat(event.getFormattedMessage()).matches("GET /api/orders/1 429 \\d+ ms");
        }
    }

    @Test
    void leavesADownstream429Alone() {
        STUB.reply(429, Map.of("Content-Type", "application/json"), "{\"from\":\"downstream\"}");

        String body = orderOf(customer()).exchange().expectStatus().isEqualTo(429)
            .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).isEqualTo("{\"from\":\"downstream\"}");
    }

    private static String customer() {
        return "customer-" + UUID.randomUUID();
    }
}
