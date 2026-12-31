package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.system.Probe.Result;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RateLimitSystemTest {

    private static final int CAPACITY = 5;
    private static final int MAX = 20;

    private final SystemStack stack = SystemStacks.of(SystemSettings.fast());
    private final GatewayCalls calls = new GatewayCalls(stack);

    @BeforeAll
    void lowerTheLimit() {
        stack.restart(Service.GATEWAY, Map.of(
            "gateway.rate-limit.replenish-rate", "1",
            "gateway.rate-limit.burst-capacity", String.valueOf(CAPACITY)));
        calls.get("/api/orders/" + UUID.randomUUID(), Map.of("X-Customer-Id", "warm-up"));
    }

    @AfterAll
    void restoreTheLimit() {
        stack.restart(Service.GATEWAY, Map.of(
            "gateway.rate-limit.replenish-rate", "1000",
            "gateway.rate-limit.burst-capacity", "2000"));
    }

    @Test
    void atLeastTheBurstCapacityOfACustomerPasses() {
        Burst burst = burst(customer());

        assertThat(burst.accepted()).isGreaterThanOrEqualTo(CAPACITY);
    }

    @Test
    void noMoreThanTheBurstCapacityAndTheRefillPass() {
        Burst burst = burst(customer());

        assertThat(burst.accepted()).isLessThanOrEqualTo(burst.mostAllowed());
    }

    @Test
    void theNextRequestAnswers429() {
        Burst burst = burst(customer());

        assertThat(burst.rejected()).isNotNull();
        assertThat(burst.rejected().status()).isEqualTo(429);
    }

    @Test
    void the429AnswerHasTheHeadersAndTheProblemFormat() {
        Result rejected = burst(customer()).rejected();

        assertSoftly(softly -> {
            softly.assertThat(rejected.header("X-RateLimit-Remaining")).isEqualTo("0");
            softly.assertThat(rejected.header("X-RateLimit-Burst-Capacity")).isEqualTo(String.valueOf(CAPACITY));
            softly.assertThat(rejected.header("X-RateLimit-Replenish-Rate")).isEqualTo("1");
            softly.assertThat(rejected.header("Content-Type")).startsWith("application/problem+json");
            softly.assertThat(rejected.body()).contains("\"status\":429");
        });
    }

    @Test
    void theOrdersOfTheCustomerAreTheAcceptedRequests() {
        String customer = customer();

        Burst burst = burst(customer);

        assertThat(calls.ordersOf(customer)).isEqualTo(burst.accepted());
    }

    @Test
    void theRejectedRequestCreatesNoOrder() {
        Burst burst = burst(customer());

        assertThat(calls.ordersWithKey(burst.rejectedKey())).isZero();
    }

    @Test
    void anotherCustomerPasses() {
        burst(customer());

        Result other = calls.createOrder(customer());

        assertThat(other.status()).isEqualTo(202);
    }

    @Test
    void theFirstAnswerCarriesTheLimitHeaders() {
        Result first = calls.createOrder(customer());

        assertSoftly(softly -> {
            softly.assertThat(first.status()).isEqualTo(202);
            softly.assertThat(first.header("X-RateLimit-Remaining")).isEqualTo(String.valueOf(CAPACITY - 1));
            softly.assertThat(first.header("X-RateLimit-Burst-Capacity")).isEqualTo(String.valueOf(CAPACITY));
            softly.assertThat(first.header("X-RateLimit-Replenish-Rate")).isEqualTo("1");
        });
    }

    @Test
    void theRejectedAnswerHasTheCorrelationId() {
        String customer = customer();
        burst(customer);

        Result rejected = calls.get("/api/orders/" + UUID.randomUUID(),
            Map.of("X-Customer-Id", customer, "X-Correlation-Id", "limit-id-1"));

        assertSoftly(softly -> {
            softly.assertThat(rejected.status()).isEqualTo(429);
            softly.assertThat(rejected.header("X-Correlation-Id")).isEqualTo("limit-id-1");
        });
    }

    @Test
    void healthIsNotLimited() {
        for (int sent = 0; sent < 30; sent++) {
            assertThat(calls.get("/actuator/health", Map.of()).status()).isEqualTo(200);
        }
    }

    private Burst burst(String customer) {
        List<String> seats = IntStream.range(0, MAX)
            .mapToObj(number -> SystemData.insertSeat(stack, GatewayCalls.EVENT_ID))
            .toList();
        long start = System.nanoTime();
        int accepted = 0;
        for (int number = 0; number < MAX; number++) {
            String key = "key-" + UUID.randomUUID();
            Result result = calls.createOrder(customer, key, seats.get(number), Map.of());
            if (result.status() == 429) {
                return new Burst(accepted, result, key, millisSince(start));
            }
            accepted++;
        }
        return new Burst(accepted, null, null, millisSince(start));
    }

    private static String customer() {
        return "cust-" + UUID.randomUUID();
    }

    private static long millisSince(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private record Burst(int accepted, Result rejected, String rejectedKey, long millis) {

        int mostAllowed() {
            return CAPACITY + (int) (millis / 1000) + 1;
        }
    }
}
