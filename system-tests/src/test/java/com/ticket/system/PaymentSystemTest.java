package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;

import com.ticket.system.OrderClient.OrderView;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentSystemTest {

    private static final String EVENT_ID = "evt-system";
    private static final Duration FINAL_STATE = Duration.ofSeconds(150);
    private static final Duration SETTLE = Duration.ofSeconds(60);

    private final SystemStack stack = SystemStacks.of(SystemSettings.fast());
    private final OrderClient client = new OrderClient(stack);

    private Flow lost;
    private Flow unresolved;
    private Flow declined;

    @BeforeAll
    void runTheScenarios() {
        lost = runLostResponse();
        unresolved = runNoReply();
        declined = runDecline();
    }

    @AfterAll
    void restoreTheDefaultMode() {
        SimulatorModes.use(stack, "SUCCESS");
    }

    @Test
    void lostResponseEndsConfirmed() {
        assertThat(lost.order().status()).isEqualTo("CONFIRMED");
    }

    @Test
    void lostResponseTakesTwoAttempts() {
        assertThat(lost.attempts()).isEqualTo(2);
    }

    @Test
    void lostResponseSellsTheSeat() {
        assertThat(lost.seatStatus()).isEqualTo("SOLD");
    }

    @Test
    void lostResponseChargesOnce() {
        assertSoftly(softly -> {
            softly.assertThat(lost.paymentRows()).isEqualTo(1L);
            softly.assertThat(lost.charged()).isEqualTo(1L);
            softly.assertThat(lost.paymentStatus()).isEqualTo("CHARGED");
        });
    }

    @Test
    void lostResponseSendsTheCommandTwice() {
        assertThat(lost.messages().process()).isEqualTo(2L);
    }

    @Test
    void theRetryHasANewCorrelationId() {
        assertThat(lost.processCorrelationIds()).isEqualTo(2L);
    }

    @Test
    void lostResponsePublishesOneResult() {
        assertSoftly(softly -> {
            softly.assertThat(lost.messages().completed()).isEqualTo(1L);
            softly.assertThat(lost.messages().declined()).isZero();
        });
    }

    @Test
    void lostResponseMarksThePayment() {
        assertThat(lost.marked()).isTrue();
    }

    @Test
    void lostResponseSendsOneConfirmSeatCommand() {
        assertThat(lost.messages().confirm()).isEqualTo(1L);
    }

    @Test
    void lostResponseSendsNoReleaseAndNoCancel() {
        assertSoftly(softly -> {
            softly.assertThat(lost.messages().release()).isZero();
            softly.assertThat(lost.messages().cancel()).isZero();
        });
    }

    @Test
    void noReplyCancelsTheOrderAsUnresolved() {
        assertSoftly(softly -> {
            softly.assertThat(unresolved.order().status()).isEqualTo("CANCELLED");
            softly.assertThat(unresolved.order().cancelReason()).isEqualTo("PAYMENT_UNRESOLVED");
        });
    }

    @Test
    void noReplyTakesThreeAttempts() {
        assertThat(unresolved.attempts()).isEqualTo(3);
    }

    @Test
    void noReplySendsTheCommandThreeTimes() {
        assertThat(unresolved.messages().process()).isEqualTo(3L);
    }

    @Test
    void noReplyReleasesTheSeat() {
        assertThat(unresolved.seatStatus()).isEqualTo("AVAILABLE");
    }

    @Test
    void noReplyRefundsTheCharge() {
        assertThat(unresolved.paymentStatus()).isEqualTo("REFUNDED");
    }

    @Test
    void noChargeRemainsAfterNoReply() {
        assertSoftly(softly -> {
            softly.assertThat(unresolved.paymentRows()).isEqualTo(1L);
            softly.assertThat(unresolved.charged()).isZero();
        });
    }

    @Test
    void noReplyPublishesOnlyTheCancelOfThePayment() {
        assertSoftly(softly -> {
            softly.assertThat(unresolved.messages().completed()).isZero();
            softly.assertThat(unresolved.messages().declined()).isZero();
            softly.assertThat(unresolved.messages().cancelled()).isEqualTo(1L);
        });
    }

    @Test
    void noReplySendsOneReleaseAndOneCancelCommand() {
        assertSoftly(softly -> {
            softly.assertThat(unresolved.messages().release()).isEqualTo(1L);
            softly.assertThat(unresolved.messages().cancel()).isEqualTo(1L);
            softly.assertThat(unresolved.messages().confirm()).isZero();
        });
    }

    @Test
    void noReplyIsNotMarkedAsPaid() {
        assertThat(unresolved.marked()).isFalse();
    }

    @Test
    void declineCancelsTheOrder() {
        assertSoftly(softly -> {
            softly.assertThat(declined.order().status()).isEqualTo("CANCELLED");
            softly.assertThat(declined.order().cancelReason()).isEqualTo("PAYMENT_DECLINED");
        });
    }

    @Test
    void declineReleasesTheSeat() {
        assertThat(declined.seatStatus()).isEqualTo("AVAILABLE");
    }

    @Test
    void declineRecordsADeclinedPayment() {
        assertSoftly(softly -> {
            softly.assertThat(declined.paymentStatus()).isEqualTo("DECLINED");
            softly.assertThat(declined.charged()).isZero();
        });
    }

    @Test
    void declineTakesOneAttempt() {
        assertSoftly(softly -> {
            softly.assertThat(declined.attempts()).isEqualTo(1);
            softly.assertThat(declined.messages().process()).isEqualTo(1L);
        });
    }

    @Test
    void declineSendsOneReleaseCommandAndNoCancel() {
        assertSoftly(softly -> {
            softly.assertThat(declined.messages().release()).isEqualTo(1L);
            softly.assertThat(declined.messages().cancel()).isZero();
        });
    }

    @Test
    void declinePublishesPaymentDeclined() {
        assertSoftly(softly -> {
            softly.assertThat(declined.messages().declined()).isEqualTo(1L);
            softly.assertThat(declined.messages().completed()).isZero();
        });
    }

    @Test
    void eachScenarioUsesItsOwnSeatAndItsOwnOrder() {
        List<Flow> flows = List.of(lost, unresolved, declined);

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

    private Flow runLostResponse() {
        SimulatorModes.use(stack, "LOST_RESPONSE");
        String seat = SystemData.insertSeat(stack, EVENT_ID);
        UUID orderId = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seat, "c-system-lost");
        client.awaitStatus(orderId, "CONFIRMED", FINAL_STATE);
        return snapshot(orderId, seat, "c-system-lost");
    }

    private Flow runNoReply() {
        SimulatorModes.use(stack, "NO_REPLY");
        String seat = SystemData.insertSeat(stack, EVENT_ID);
        UUID orderId = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seat, "c-system-silent");
        client.awaitStatus(orderId, "CANCELLED", FINAL_STATE);
        waitFor(() -> "AVAILABLE".equals(seatStatus(seat))
            && "REFUNDED".equals(paymentStatus(orderId))
            && outbox(Service.PAYMENT, orderId, "PaymentCancelled") == 1L);
        return snapshot(orderId, seat, "c-system-silent");
    }

    private Flow runDecline() {
        SimulatorModes.use(stack, "DECLINE");
        String seat = SystemData.insertSeat(stack, EVENT_ID);
        UUID orderId = client.create("key-" + UUID.randomUUID(), "cust-system", EVENT_ID, seat, "c-system-decline");
        client.awaitStatus(orderId, "CANCELLED", FINAL_STATE);
        waitFor(() -> "AVAILABLE".equals(seatStatus(seat)));
        return snapshot(orderId, seat, "c-system-decline");
    }

    private Flow snapshot(UUID orderId, String seat, String correlationId) {
        long rows = stack.count(Service.PAYMENT, "SELECT count(*) FROM payment WHERE order_id = ?", orderId);
        Messages messages = new Messages(
            outbox(Service.ORDER, orderId, "ProcessPaymentCommand"),
            outbox(Service.ORDER, orderId, "ConfirmSeatCommand"),
            outbox(Service.ORDER, orderId, "ReleaseSeatCommand"),
            outbox(Service.ORDER, orderId, "CancelPaymentCommand"),
            outbox(Service.PAYMENT, orderId, "PaymentCompleted"),
            outbox(Service.PAYMENT, orderId, "PaymentDeclined"),
            outbox(Service.PAYMENT, orderId, "PaymentCancelled"));
        return new Flow(
            orderId,
            seat,
            client.read(orderId),
            (int) stack.count(Service.ORDER, "SELECT payment_attempts FROM orders WHERE id = ?", orderId),
            stack.count(Service.ORDER,
                "SELECT count(*) FROM orders WHERE id = ? AND payment_completed_at IS NOT NULL", orderId) == 1L,
            seatStatus(seat),
            rows,
            stack.count(Service.PAYMENT,
                "SELECT count(*) FROM payment WHERE order_id = ? AND status = 'CHARGED'", orderId),
            paymentStatus(orderId),
            messages,
            stack.count(Service.ORDER, """
                SELECT count(DISTINCT payload->>'correlationId') FROM outbox_event
                WHERE message_key = ? AND payload->>'type' = 'ProcessPaymentCommand'
                """, orderId.toString()));
    }

    private long outbox(Service service, UUID orderId, String type) {
        return stack.count(service,
            "SELECT count(*) FROM outbox_event WHERE message_key = ? AND payload->>'type' = ?",
            orderId.toString(), type);
    }

    private String seatStatus(String seat) {
        return stack.text(Service.INVENTORY,
            "SELECT status FROM seat_inventory WHERE event_id = ? AND seat_id = ?", EVENT_ID, seat);
    }

    private String paymentStatus(UUID orderId) {
        long rows = stack.count(Service.PAYMENT, "SELECT count(*) FROM payment WHERE order_id = ?", orderId);
        if (rows == 0L) {
            return null;
        }
        return stack.text(Service.PAYMENT, "SELECT status FROM payment WHERE order_id = ?", orderId);
    }

    private static void waitFor(BooleanSupplier condition) {
        await().atMost(SETTLE).pollInterval(Duration.ofMillis(500)).until(condition::getAsBoolean);
    }

    private record Messages(
        long process, long confirm, long release, long cancel, long completed, long declined, long cancelled) {
    }

    private record Flow(
        UUID orderId,
        String seatId,
        OrderView order,
        int attempts,
        boolean marked,
        String seatStatus,
        long paymentRows,
        long charged,
        String paymentStatus,
        Messages messages,
        long processCorrelationIds) {
    }
}
