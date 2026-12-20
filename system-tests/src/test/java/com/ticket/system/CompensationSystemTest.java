package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.system.OrderClient.OrderView;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CompensationSystemTest {

    private static final String EVENT_ID = "evt-system";
    private static final Duration FINAL_STATE = Duration.ofSeconds(150);

    private final SystemStack stack = SystemStacks.of(SystemSettings.fast());
    private final OrderClient client = new OrderClient(stack);
    private final SystemObservations observe = new SystemObservations(stack);

    private boolean inventoryChanged;
    private UUID otherOrder;
    private Flow seatLost;
    private Flow late;
    private Flow holdExpired;

    @BeforeAll
    void runTheScenarios() {
        seatLost = runSeatLost();
        late = runLatePayment();
        holdExpired = runHoldExpired();
    }

    @AfterAll
    void restoreTheDefaults() {
        if (inventoryChanged) {
            stack.restart(Service.INVENTORY,
                Map.of("inventory.hold.duration", "10m", "inventory.hold.expiry.interval", "30s"));
        }
        SimulatorModes.use(stack, "SUCCESS");
    }

    @Test
    void seatLostCancelsTheOrder() {
        assertSoftly(softly -> {
            softly.assertThat(seatLost.order().status()).isEqualTo("CANCELLED");
            softly.assertThat(seatLost.order().cancelReason()).isEqualTo("SEAT_LOST");
        });
    }

    @Test
    void seatLostTakesTwoAttempts() {
        assertThat(seatLost.attempts()).isEqualTo(2);
    }

    @Test
    void seatLostLeavesTheSeatWithTheOtherOrder() {
        assertSoftly(softly -> {
            softly.assertThat(seatLost.seatStatus()).isEqualTo("SOLD");
            softly.assertThat(seatLost.seatHolder()).isEqualTo(otherOrder.toString());
        });
    }

    @Test
    void seatLostRefundsThePayment() {
        assertSoftly(softly -> {
            softly.assertThat(seatLost.paymentStatus()).isEqualTo("REFUNDED");
            softly.assertThat(seatLost.paymentRows()).isEqualTo(1L);
            softly.assertThat(seatLost.charged()).isZero();
        });
    }

    @Test
    void seatLostSendsTheConfirmAndThenTheCancel() {
        assertSoftly(softly -> {
            softly.assertThat(seatLost.counts().process()).isEqualTo(2L);
            softly.assertThat(seatLost.counts().confirm()).isEqualTo(1L);
            softly.assertThat(seatLost.counts().cancel()).isEqualTo(1L);
            softly.assertThat(seatLost.counts().release()).isZero();
        });
    }

    @Test
    void seatLostReportsThatTheSeatWasTaken() {
        assertSoftly(softly -> {
            softly.assertThat(seatLost.counts().confirmFailed()).isEqualTo(1L);
            softly.assertThat(seatLost.counts().seatConfirmed()).isZero();
            softly.assertThat(seatLost.confirmFailedReason()).isEqualTo("SEAT_TAKEN");
        });
    }

    @Test
    void seatLostPublishesTheStoredResultAndTheCancel() {
        assertSoftly(softly -> {
            softly.assertThat(seatLost.counts().completed()).isEqualTo(1L);
            softly.assertThat(seatLost.counts().paymentCancelled()).isEqualTo(1L);
        });
    }

    @Test
    void holdExpiredCancelsTheOrder() {
        assertSoftly(softly -> {
            softly.assertThat(holdExpired.order().status()).isEqualTo("CANCELLED");
            softly.assertThat(holdExpired.order().cancelReason()).isEqualTo("HOLD_EXPIRED");
        });
    }

    @Test
    void holdExpiredFreesTheSeat() {
        assertSoftly(softly -> {
            softly.assertThat(holdExpired.seatStatus()).isEqualTo("AVAILABLE");
            softly.assertThat(holdExpired.seatHolder()).isNull();
        });
    }

    @Test
    void holdExpiredRefundsThePayment() {
        assertSoftly(softly -> {
            softly.assertThat(holdExpired.paymentStatus()).isEqualTo("REFUNDED");
            softly.assertThat(holdExpired.paymentRows()).isEqualTo(1L);
            softly.assertThat(holdExpired.charged()).isZero();
        });
    }

    @Test
    void holdExpiredSendsOneCancelAndNoReleaseAndNoConfirm() {
        assertSoftly(softly -> {
            softly.assertThat(holdExpired.counts().cancel()).isEqualTo(1L);
            softly.assertThat(holdExpired.counts().release()).isZero();
            softly.assertThat(holdExpired.counts().confirm()).isZero();
        });
    }

    @Test
    void holdExpiredReportsTheExpiry() {
        assertThat(holdExpired.counts().holdExpired()).isEqualTo(1L);
    }

    @Test
    void holdExpiredIsNotMarkedAsPaid() {
        assertThat(holdExpired.marked()).isFalse();
    }

    @Test
    void aLatePaymentKeepsTheOrderCancelled() {
        assertSoftly(softly -> {
            softly.assertThat(late.order().status()).isEqualTo("CANCELLED");
            softly.assertThat(late.order().cancelReason()).isEqualTo("HOLD_EXPIRED");
        });
    }

    @Test
    void aLatePaymentRefundsTheCharge() {
        assertSoftly(softly -> {
            softly.assertThat(late.paymentStatus()).isEqualTo("REFUNDED");
            softly.assertThat(late.paymentRows()).isEqualTo(1L);
            softly.assertThat(late.charged()).isZero();
        });
    }

    @Test
    void aLatePaymentSendsOneCancelCommandAndNoConfirm() {
        assertSoftly(softly -> {
            softly.assertThat(late.counts().cancel()).isEqualTo(1L);
            softly.assertThat(late.counts().confirm()).isZero();
        });
    }

    @Test
    void aLatePaymentPublishesThePaymentCancelled() {
        assertThat(late.counts().paymentCancelled()).isEqualTo(1L);
    }

    @Test
    void aLatePaymentKeepsTheSeatAvailable() {
        assertThat(late.seatStatus()).isEqualTo("AVAILABLE");
    }

    @Test
    void eachScenarioUsesItsOwnSeatAndItsOwnOrder() {
        List<Flow> flows = List.of(seatLost, late, holdExpired);

        assertSoftly(softly -> {
            softly.assertThat(flows.stream().map(Flow::seatId).distinct().count()).isEqualTo(3L);
            softly.assertThat(flows.stream().map(Flow::orderId).distinct().count()).isEqualTo(3L);
        });
    }

    @Test
    void everyServiceIsStillUp() {
        for (Service service : Service.values()) {
            assertThat(stack.health(service)).as(service.serviceName()).contains("\"UP\"");
        }
    }

    private Flow runSeatLost() {
        SimulatorModes.use(stack, "LOST_RESPONSE");
        String seat = SystemData.insertSeat(stack, EVENT_ID);
        UUID orderId = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seat, "c-system-seat-lost");
        observe.waitFor(() -> "HELD".equals(observe.seatStatus(seat))
            && orderId.toString().equals(observe.seatHolder(seat)));
        otherOrder = UUID.randomUUID();
        stack.update(Service.INVENTORY, """
            UPDATE seat_inventory
            SET status = 'SOLD', held_by_order_id = ?, hold_expires_at = NULL, version = version + 1
            WHERE event_id = ? AND seat_id = ?
            """, otherOrder, EVENT_ID, seat);
        client.awaitStatus(orderId, "CANCELLED", FINAL_STATE);
        observe.waitFor(() -> "REFUNDED".equals(observe.paymentStatus(orderId)));
        return snapshot(orderId, seat);
    }

    private Flow runLatePayment() {
        SimulatorModes.use(stack, "NO_REPLY");
        String seat = SystemData.insertSeat(stack, EVENT_ID);
        UUID orderId = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seat, "c-system-late");
        observe.waitFor(() -> "CHARGED".equals(observe.paymentStatus(orderId)));
        stack.update(Service.ORDER, """
            UPDATE orders
            SET status = 'CANCELLED', cancel_reason = 'HOLD_EXPIRED', version = version + 1
            WHERE id = ? AND status = 'AWAITING_PAYMENT'
            """, orderId);
        stack.update(Service.INVENTORY, """
            UPDATE seat_inventory
            SET status = 'AVAILABLE', held_by_order_id = NULL, hold_expires_at = NULL, version = version + 1
            WHERE event_id = ? AND seat_id = ?
            """, EVENT_ID, seat);
        stack.publish("payment.events", orderId.toString(), paymentCompleted(orderId));
        observe.waitFor(() -> "REFUNDED".equals(observe.paymentStatus(orderId)));
        return snapshot(orderId, seat);
    }

    private Flow runHoldExpired() {
        SimulatorModes.use(stack, "NO_REPLY");
        inventoryChanged = true;
        stack.restart(Service.INVENTORY,
            Map.of("inventory.hold.duration", "6s", "inventory.hold.expiry.interval", "1s"));
        String seat = SystemData.insertSeat(stack, EVENT_ID);
        UUID orderId = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seat, "c-system-expired");
        client.awaitStatus(orderId, "CANCELLED", FINAL_STATE);
        observe.waitFor(() -> "REFUNDED".equals(observe.paymentStatus(orderId))
            && "AVAILABLE".equals(observe.seatStatus(seat)));
        return snapshot(orderId, seat);
    }

    private Flow snapshot(UUID orderId, String seat) {
        Counts counts = new Counts(
            observe.orderMessages(orderId, "ProcessPaymentCommand"),
            observe.orderMessages(orderId, "ConfirmSeatCommand"),
            observe.orderMessages(orderId, "ReleaseSeatCommand"),
            observe.orderMessages(orderId, "CancelPaymentCommand"),
            observe.inventoryMessages(orderId, "SeatConfirmed"),
            observe.inventoryMessages(orderId, "SeatConfirmFailed"),
            observe.inventoryMessages(orderId, "SeatHoldExpired"),
            observe.paymentMessages(orderId, "PaymentCompleted"),
            observe.paymentMessages(orderId, "PaymentCancelled"));
        return new Flow(
            orderId,
            seat,
            client.read(orderId),
            observe.attempts(orderId),
            observe.marked(orderId),
            observe.seatStatus(seat),
            observe.seatHolder(seat),
            observe.paymentRows(orderId),
            observe.paymentsWithStatus(orderId, "CHARGED"),
            observe.paymentStatus(orderId),
            observe.confirmFailedReason(orderId),
            counts);
    }

    private static String paymentCompleted(UUID orderId) {
        return "{\"messageId\":\"" + UUID.randomUUID() + "\",\"correlationId\":\"c-system-late\","
            + "\"type\":\"PaymentCompleted\",\"occurredAt\":\"2026-12-20T10:15:30.123Z\","
            + "\"payload\":{\"paymentRequestId\":\"" + orderId + "\",\"orderId\":\"" + orderId
            + "\",\"amount\":\"49.9000\"}}";
    }

    private record Counts(
        long process,
        long confirm,
        long release,
        long cancel,
        long seatConfirmed,
        long confirmFailed,
        long holdExpired,
        long completed,
        long paymentCancelled) {
    }

    private record Flow(
        UUID orderId,
        String seatId,
        OrderView order,
        int attempts,
        boolean marked,
        String seatStatus,
        String seatHolder,
        long paymentRows,
        long charged,
        String paymentStatus,
        String confirmFailedReason,
        Counts counts) {
    }
}
