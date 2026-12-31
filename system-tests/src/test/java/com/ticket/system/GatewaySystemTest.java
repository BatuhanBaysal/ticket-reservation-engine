package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.system.Probe.Result;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class GatewaySystemTest {

    private static final String HEADER = "X-Correlation-Id";
    private static final Duration WAIT = Duration.ofSeconds(90);

    private final SystemStack stack = SystemStacks.of(SystemSettings.fast());
    private final GatewayCalls calls = new GatewayCalls(stack);
    private final OrderClient client = new OrderClient(stack);
    private final Probe probe = new Probe();

    @Test
    void anIdOfTheClientIsInTheAnswer() {
        String id = "c-gw-" + UUID.randomUUID();

        Result result = createWithId(id);

        assertThat(result.header(HEADER)).isEqualTo(id);
    }

    @Test
    void anIdOfTheClientIsInTheMessagesOfTheThreeServices() {
        String id = "c-gw-" + UUID.randomUUID();
        Result result = createWithId(id);
        client.awaitStatus(GatewayCalls.orderIdOf(result), "CONFIRMED", WAIT);

        assertTheThreeServicesCarry(id);
    }

    @Test
    void aGeneratedIdIsInTheAnswer() {
        Result result = calls.createOrder("cust-" + UUID.randomUUID());

        assertThat(UUID.fromString(result.header(HEADER))).isNotNull();
    }

    @Test
    void aGeneratedIdIsInTheMessagesOfTheThreeServices() {
        Result result = calls.createOrder("cust-" + UUID.randomUUID());
        String id = result.header(HEADER);
        client.awaitStatus(GatewayCalls.orderIdOf(result), "CONFIRMED", WAIT);

        assertTheThreeServicesCarry(id);
    }

    @Test
    void anInvalidIdIsReplaced() {
        Result result = createWithId("not a valid id");

        String answer = result.header(HEADER);
        assertSoftly(softly -> {
            softly.assertThat(answer).isNotEqualTo("not a valid id");
            softly.assertThat(UUID.fromString(answer)).isNotNull();
        });
    }

    @Test
    void twoOrdersGetTwoGeneratedIds() {
        String first = calls.createOrder("cust-" + UUID.randomUUID()).header(HEADER);
        String second = calls.createOrder("cust-" + UUID.randomUUID()).header(HEADER);

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void aDirectPostWithAWrongSecretCreatesNoOrder() {
        String key = "key-" + UUID.randomUUID();
        String seat = SystemData.insertSeat(stack, GatewayCalls.EVENT_ID);
        Map<String, String> headers = Map.of(
            "Idempotency-Key", key, "X-Customer-Id", "cust-wrong", "X-Internal-Secret", "wrong-secret");

        Result result = probe.post(stack.url(Service.ORDER) + "/orders", headers, body(seat));

        assertSoftly(softly -> {
            softly.assertThat(result.status()).isEqualTo(401);
            softly.assertThat(calls.ordersWithKey(key)).isZero();
        });
    }

    @Test
    void aForgedSecretThroughTheGatewayIsReplacedAndTheOrderIsCreated() {
        String key = "key-" + UUID.randomUUID();
        String seat = SystemData.insertSeat(stack, GatewayCalls.EVENT_ID);

        Result result = calls.createOrder("cust-forged", key, seat, Map.of("X-Internal-Secret", "forged"));

        assertSoftly(softly -> {
            softly.assertThat(result.status()).isEqualTo(202);
            softly.assertThat(calls.ordersWithKey(key)).isEqualTo(1L);
        });
    }

    @Test
    void theLocationLeadsToTheOrder() {
        Result created = calls.createOrder("cust-" + UUID.randomUUID());
        UUID orderId = GatewayCalls.orderIdOf(created);
        String location = created.header("Location");

        Result read = calls.get(location, Map.of());

        assertSoftly(softly -> {
            softly.assertThat(created.status()).isEqualTo(202);
            softly.assertThat(location).isEqualTo("/api/orders/" + orderId);
            softly.assertThat(read.status()).isEqualTo(200);
            softly.assertThat(read.body()).contains("\"orderId\":\"" + orderId + "\"");
        });
    }

    @Test
    void aReadThroughTheLocationCarriesTheCorrelationId() {
        Result created = calls.createOrder("cust-" + UUID.randomUUID());

        Result read = calls.get(created.header("Location"), Map.of(HEADER, "read-id-1"));

        assertThat(read.header(HEADER)).isEqualTo("read-id-1");
    }

    private Result createWithId(String id) {
        String seat = SystemData.insertSeat(stack, GatewayCalls.EVENT_ID);
        Map<String, String> extra = new HashMap<>();
        extra.put(HEADER, id);
        return calls.createOrder("cust-" + UUID.randomUUID(), "key-" + UUID.randomUUID(), seat, extra);
    }

    private void assertTheThreeServicesCarry(String id) {
        assertSoftly(softly -> {
            softly.assertThat(calls.messages(Service.ORDER, id)).as("order-service").isEqualTo(3L);
            softly.assertThat(calls.messages(Service.INVENTORY, id)).as("inventory-service").isEqualTo(2L);
            softly.assertThat(calls.messages(Service.PAYMENT, id)).as("payment-service").isEqualTo(1L);
        });
    }

    private static String body(String seat) {
        return "{\"eventId\":\"" + GatewayCalls.EVENT_ID + "\",\"seatId\":\"" + seat + "\"}";
    }
}
