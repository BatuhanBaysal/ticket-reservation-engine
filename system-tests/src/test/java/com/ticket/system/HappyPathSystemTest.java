package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;

import com.ticket.system.OrderClient.OrderView;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HappyPathSystemTest {

    private static final String EVENT_ID = "evt-system";
    private static final String CORRELATION_ID = "c-system-happy";
    private static final Duration WAIT = Duration.ofSeconds(90);

    private final SystemStack stack = SystemStacks.of(SystemSettings.fast());
    private final OrderClient client = new OrderClient(stack);

    private String seatId;
    private UUID orderId;
    private OrderView confirmed;

    @BeforeAll
    void runTheHappyPath() {
        seatId = insertSeat();
        orderId = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seatId, CORRELATION_ID);
        confirmed = client.awaitStatus(orderId, "CONFIRMED", WAIT);
    }

    @AfterAll
    void restoreTheDefaultMode() {
        stack.restart(Service.PAYMENT, "payment.simulator.mode", "SUCCESS");
    }

    @Test
    @Order(1)
    void everyServiceIsUp() {
        for (Service service : Service.values()) {
            assertThat(stack.health(service)).as(service.serviceName()).contains("\"UP\"");
        }
    }

    @Test
    @Order(2)
    void theOrderEndsConfirmed() {
        assertThat(confirmed.status()).isEqualTo("CONFIRMED");
    }

    @Test
    @Order(3)
    void theOrderKeepsThePriceOfTheSeat() {
        assertThat(confirmed.amount()).isEqualByComparingTo("49.9000");
    }

    @Test
    @Order(4)
    void theSeatIsSold() {
        assertThat(seatStatus(seatId)).isEqualTo("SOLD");
    }

    @Test
    @Order(5)
    void onePaymentIsCharged() {
        long all = stack.count(Service.PAYMENT, "SELECT count(*) FROM payment WHERE order_id = ?", orderId);
        long charged = stack.count(
            Service.PAYMENT, "SELECT count(*) FROM payment WHERE order_id = ? AND status = 'CHARGED'", orderId);

        assertSoftly(softly -> {
            softly.assertThat(all).isEqualTo(1L);
            softly.assertThat(charged).isEqualTo(1L);
        });
    }

    @Test
    @Order(6)
    void theCorrelationIdOfTheRequestIsInEveryMessage() {
        String sql = "SELECT count(*) FROM outbox_event WHERE payload->>'correlationId' = ?";

        assertSoftly(softly -> {
            softly.assertThat(stack.count(Service.ORDER, sql, CORRELATION_ID)).isEqualTo(3L);
            softly.assertThat(stack.count(Service.INVENTORY, sql, CORRELATION_ID)).isEqualTo(2L);
            softly.assertThat(stack.count(Service.PAYMENT, sql, CORRELATION_ID)).isEqualTo(1L);
        });
    }

    @Test
    @Order(7)
    void everyOutboxRowIsPublished() {
        String sql = "SELECT count(*) FROM outbox_event WHERE payload->>'correlationId' = ? AND published_at IS NULL";

        await().atMost(Duration.ofSeconds(30)).until(() ->
            stack.count(Service.ORDER, sql, CORRELATION_ID) == 0L
                && stack.count(Service.INVENTORY, sql, CORRELATION_ID) == 0L
                && stack.count(Service.PAYMENT, sql, CORRELATION_ID) == 0L);
    }

    @Test
    @Order(8)
    void theSameRequestTwiceGivesOneOrder() {
        String seat = insertSeat();
        String key = "key-" + UUID.randomUUID();

        UUID first = client.create(key, "cust-system", EVENT_ID, seat, "c-system-twice");
        UUID second = client.create(key, "cust-system", EVENT_ID, seat, "c-system-twice");

        long orders = stack.count(Service.ORDER, "SELECT count(*) FROM orders WHERE idempotency_key = ?", key);
        assertSoftly(softly -> {
            softly.assertThat(second).isEqualTo(first);
            softly.assertThat(orders).isEqualTo(1L);
        });
    }

    @Test
    @Order(9)
    void aSettingOfOneServiceChangesWithoutTheOthers() {
        String inventoryBefore = stack.containerId(Service.INVENTORY);
        String orderBefore = stack.containerId(Service.ORDER);
        String paymentBefore = stack.containerId(Service.PAYMENT);

        stack.restart(Service.PAYMENT, "payment.simulator.mode", "DECLINE");

        assertSoftly(softly -> {
            softly.assertThat(stack.containerId(Service.PAYMENT)).isNotEqualTo(paymentBefore);
            softly.assertThat(stack.containerId(Service.INVENTORY)).isEqualTo(inventoryBefore);
            softly.assertThat(stack.containerId(Service.ORDER)).isEqualTo(orderBefore);
            softly.assertThat(stack.environmentOf(Service.PAYMENT)).containsEntry("PAYMENT_SIMULATOR_MODE", "DECLINE");
            softly.assertThat(stack.environmentOf(Service.ORDER)).doesNotContainKey("PAYMENT_SIMULATOR_MODE");
            softly.assertThat(stack.environmentOf(Service.INVENTORY)).doesNotContainKey("PAYMENT_SIMULATOR_MODE");
            for (Service service : Service.values()) {
                softly.assertThat(stack.health(service)).as(service.serviceName()).contains("\"UP\"");
            }
        });
    }

    @Test
    @Order(10)
    void theNewSettingTakesEffect() {
        String seat = insertSeat();
        UUID declinedOrder = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seat, "c-system-decline");

        OrderView declined = client.awaitStatus(declinedOrder, "CANCELLED", WAIT);

        await().atMost(Duration.ofSeconds(30)).until(() -> "AVAILABLE".equals(seatStatus(seat)));
        assertSoftly(softly -> {
            softly.assertThat(declined.cancelReason()).isEqualTo("PAYMENT_DECLINED");
            softly.assertThat(stack.text(Service.PAYMENT,
                "SELECT status FROM payment WHERE order_id = ?", declinedOrder)).isEqualTo("DECLINED");
        });
    }

    private String insertSeat() {
        String seat = "S-" + UUID.randomUUID().toString().substring(0, 8);
        stack.update(Service.INVENTORY, """
            INSERT INTO seat_inventory (id, event_id, seat_id, status, price, version)
            VALUES (gen_random_uuid(), ?, ?, 'AVAILABLE', 49.9, 0)
            """, EVENT_ID, seat);
        return seat;
    }

    private String seatStatus(String seat) {
        return stack.text(Service.INVENTORY,
            "SELECT status FROM seat_inventory WHERE event_id = ? AND seat_id = ?", EVENT_ID, seat);
    }
}
