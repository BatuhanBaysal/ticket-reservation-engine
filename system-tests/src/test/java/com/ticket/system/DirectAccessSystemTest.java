package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.system.Probe.Result;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DirectAccessSystemTest {

    private static final String EVENT_ID = "evt-system";

    private final SystemStack stack = SystemStacks.of(SystemSettings.fast());
    private final Probe probe = new Probe();

    @Test
    void aDirectCallWithoutTheSecretAnswers401() {
        Result result = probe.get(direct("/orders/" + UUID.randomUUID()), Map.of());

        assertThat(result.status()).isEqualTo(401);
    }

    @Test
    void aDirectCallWithAWrongSecretAnswers401() {
        Result result = probe.get(direct("/orders/" + UUID.randomUUID()), Map.of("X-Internal-Secret", "wrong"));

        assertThat(result.status()).isEqualTo(401);
    }

    @Test
    void aDirectCallWithTheRightSecretIsAnswered() {
        Result result = probe.get(direct("/orders/" + UUID.randomUUID()), secret());

        assertThat(result.status()).isEqualTo(404);
    }

    @Test
    void theUnauthorizedAnswerIsAProblemJson() {
        Result result = probe.get(direct("/orders/" + UUID.randomUUID()), Map.of());

        assertSoftly(softly -> {
            softly.assertThat(result.header("Content-Type")).startsWith("application/problem+json");
            softly.assertThat(result.body()).contains("\"status\":401").contains("\"title\":\"Unauthorized\"");
        });
    }

    @Test
    void aDirectPostWithoutTheSecretCreatesNoOrder() {
        String key = "key-" + UUID.randomUUID();
        String seat = SystemData.insertSeat(stack, EVENT_ID);

        Result result = probe.post(direct("/orders"), orderHeaders(key, Map.of()), body(seat));

        long orders = stack.count(Service.ORDER, "SELECT count(*) FROM orders WHERE idempotency_key = ?", key);
        assertSoftly(softly -> {
            softly.assertThat(result.status()).isEqualTo(401);
            softly.assertThat(orders).isZero();
        });
    }

    @Test
    void aDirectPostWithTheSecretIsAccepted() {
        String seat = SystemData.insertSeat(stack, EVENT_ID);

        Result result = probe.post(direct("/orders"), orderHeaders("key-" + UUID.randomUUID(), secret()), body(seat));

        assertSoftly(softly -> {
            softly.assertThat(result.status()).isEqualTo(202);
            softly.assertThat(result.header("Location")).startsWith("/orders/");
        });
    }

    @Test
    void theHealthEndpointOfOrderServiceNeedsNoSecret() {
        Result result = probe.get(direct("/actuator/health"), Map.of());

        assertThat(result.status()).isEqualTo(200);
    }

    @Test
    void theGatewayAddsTheSecret() {
        Result result = probe.get(gateway("/api/orders/" + UUID.randomUUID()), Map.of());

        assertThat(result.status()).isEqualTo(404);
    }

    @Test
    void aSecretOfTheClientIsReplacedByTheGateway() {
        Result result = probe.get(gateway("/api/orders/" + UUID.randomUUID()), Map.of("X-Internal-Secret", "forged"));

        assertThat(result.status()).isEqualTo(404);
    }

    @Test
    void aPathWithoutARouteAnswers404InTheProblemFormat() {
        Result result = probe.get(gateway("/unknown"), Map.of());

        assertSoftly(softly -> {
            softly.assertThat(result.status()).isEqualTo(404);
            softly.assertThat(result.header("Content-Type")).startsWith("application/problem+json");
        });
    }

    @Test
    void theLocationOfAnAcceptedOrderPointsToTheGateway() {
        String seat = SystemData.insertSeat(stack, EVENT_ID);

        Result result = probe.post(gateway("/api/orders"), orderHeaders("key-" + UUID.randomUUID(), Map.of()), body(seat));

        assertSoftly(softly -> {
            softly.assertThat(result.status()).isEqualTo(202);
            softly.assertThat(result.header("Location")).startsWith("/api/orders/");
        });
    }

    @Test
    void theGatewayAnswersWithTheCorrelationIdOfTheRequest() {
        Result result = probe.get(gateway("/api/orders/" + UUID.randomUUID()), Map.of("X-Correlation-Id", "direct-id-1"));

        assertThat(result.header("X-Correlation-Id")).isEqualTo("direct-id-1");
    }

    private String direct(String path) {
        return stack.url(Service.ORDER) + path;
    }

    private String gateway(String path) {
        return stack.url(Service.GATEWAY) + path;
    }

    private Map<String, String> secret() {
        return Map.of("X-Internal-Secret", stack.internalSecret());
    }

    private static Map<String, String> orderHeaders(String key, Map<String, String> extra) {
        Map<String, String> headers = new java.util.HashMap<>(extra);
        headers.put("Idempotency-Key", key);
        headers.put("X-Customer-Id", "cust-system");
        return headers;
    }

    private static String body(String seat) {
        return "{\"eventId\":\"" + EVENT_ID + "\",\"seatId\":\"" + seat + "\"}";
    }
}
