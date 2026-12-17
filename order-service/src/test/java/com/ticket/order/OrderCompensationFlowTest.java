package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.SeatConfirmFailed;
import com.ticket.events.inventory.SeatConfirmed;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.events.inventory.SeatHoldExpired;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.repository.OrderRepository;
import com.ticket.order.service.InboxProcessor;
import com.ticket.order.service.PaymentRetry;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OrderCompensationFlowTest {

    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final String CORRELATION_ID = "c-7f3a91";
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-17T10:15:30.123Z");
    private static final Instant DEADLINE = Instant.parse("2026-12-17T10:16:00Z");

    @Autowired
    private InboxProcessor processor;

    @Autowired
    private PaymentRetry retry;

    @Autowired
    private OrderRepository orders;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MessageCodec codec;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void emptyTheTables() {
        jdbc.sql("DELETE FROM outbox_event").update();
        jdbc.sql("DELETE FROM processed_message").update();
        jdbc.sql("DELETE FROM orders").update();
    }

    @Test
    void sendsCancelPaymentCommandOnSeatConfirmFailed() {
        Order order = paidOrder();

        processor.process(seatConfirmFailed(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.PAYMENT_COMMANDS);
            assertThat(row.key()).isEqualTo(order.getId().toString());
            assertThat(row.envelope().payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
            assertThat(row.envelope().correlationId()).isEqualTo(CORRELATION_ID);
        });
    }

    @Test
    void cancelsTheOrderWithSeatLost() {
        Order order = paidOrder();

        processor.process(seatConfirmFailed(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.SEAT_LOST);
        });
    }

    @Test
    void theCancelledOrderKeepsItsAmountAndItsMark() {
        Order order = paidOrder();

        processor.process(seatConfirmFailed(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
            softly.assertThat(read.getPaymentCompletedAt()).isNotNull();
        });
    }

    @Test
    void aSeatConfirmFailedForAConfirmedOrderChangesNothing() {
        Order order = confirmedOrder();

        processor.process(seatConfirmFailed(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).isEmpty();
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void theSameSeatConfirmFailedTwiceHasOneEffect() {
        Order order = paidOrder();
        MessageEnvelope<SeatConfirmFailed> message = seatConfirmFailed(order.getId());
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void aSecondSeatConfirmFailedWithAnotherMessageIdSendsNothing() {
        Order order = paidOrder();
        processor.process(seatConfirmFailed(order.getId()));

        processor.process(seatConfirmFailed(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(2L);
        });
    }

    @Test
    void sendsCancelPaymentCommandOnSeatHoldExpired() {
        Order order = awaitingOrder();

        processor.process(seatHoldExpired(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.PAYMENT_COMMANDS);
            assertThat(row.key()).isEqualTo(order.getId().toString());
            assertThat(row.envelope().payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
            assertThat(row.envelope().correlationId()).isEqualTo(CORRELATION_ID);
        });
    }

    @Test
    void cancelsTheOrderWithHoldExpired() {
        Order order = awaitingOrder();

        processor.process(seatHoldExpired(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.HOLD_EXPIRED);
        });
    }

    @Test
    void aSeatHoldExpiredAfterThePaymentCompletedChangesNothing() {
        Order order = paidOrder();
        Long version = order.getVersion();

        processor.process(seatHoldExpired(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(read.getVersion()).isEqualTo(version);
            softly.assertThat(outboxRows()).isEmpty();
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void aFollowingSeatConfirmedEndsConfirmed() {
        Order order = paidOrder();
        processor.process(seatHoldExpired(order.getId()));

        processor.process(seatConfirmed(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aSeatHoldExpiredForAPendingOrderChangesNothing() {
        Order order = pendingOrder();

        processor.process(seatHoldExpired(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aSeatHoldExpiredForACancelledOrderChangesNothing() {
        Order order = awaiting();
        order.cancel(CancelReason.PAYMENT_DECLINED);
        orders.saveAndFlush(order);

        processor.process(seatHoldExpired(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getCancelReason()).isEqualTo(CancelReason.PAYMENT_DECLINED);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void theSameSeatHoldExpiredTwiceHasOneEffect() {
        Order order = awaitingOrder();
        MessageEnvelope<SeatHoldExpired> message = seatHoldExpired(order.getId());
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void aLatePaymentCompletedAfterAHoldExpiredCancelSendsCancelPaymentCommandAgain() {
        Order order = awaitingOrder();
        processor.process(seatHoldExpired(order.getId()));

        processor.process(paymentCompleted(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(types()).containsExactly(
                MessageTypes.CANCEL_PAYMENT_COMMAND, MessageTypes.CANCEL_PAYMENT_COMMAND);
            softly.assertThat(reload(order).getCancelReason()).isEqualTo(CancelReason.HOLD_EXPIRED);
        });
    }

    @Test
    void theRetryJobLeavesAnOrderThatAHoldExpiredCancelled() {
        Order order = awaiting();
        order.retryPayment(Instant.now().minusSeconds(10));
        orders.saveAndFlush(order);
        processor.process(seatHoldExpired(order.getId()));

        int retried = retry.retryOverdueOrders();
        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isZero();
            softly.assertThat(cancelled).isZero();
            softly.assertThat(outboxRows()).hasSize(1);
        });
    }

    @Test
    void rollsTheCancelAndTheCommandBackWhenAnExceptionFollows() {
        Order order = awaitingOrder();
        MessageEnvelope<SeatHoldExpired> message = seatHoldExpired(order.getId());
        Consumer<TransactionStatus> processThenFail = status -> {
            processor.process(message);
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(processThenFail));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(outboxRows()).isEmpty();
            softly.assertThat(inboxRows()).isZero();
        });
    }

    @Test
    void theSagaWalksTheLostSeatPath() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));
        processor.process(paymentCompleted(order.getId()));
        processor.process(seatConfirmFailed(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.SEAT_LOST);
            softly.assertThat(types()).containsExactly(
                MessageTypes.PROCESS_PAYMENT_COMMAND,
                MessageTypes.CONFIRM_SEAT_COMMAND,
                MessageTypes.CANCEL_PAYMENT_COMMAND);
        });
    }

    @Test
    void theSagaWalksTheHoldExpiredPath() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));
        processor.process(seatHoldExpired(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.HOLD_EXPIRED);
            softly.assertThat(types()).containsExactly(
                MessageTypes.PROCESS_PAYMENT_COMMAND, MessageTypes.CANCEL_PAYMENT_COMMAND);
        });
    }

    @Test
    void theSagaWalksTheExpiredThenConfirmedPath() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));
        processor.process(paymentCompleted(order.getId()));
        processor.process(seatHoldExpired(order.getId()));
        processor.process(seatConfirmed(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(types()).containsExactly(
                MessageTypes.PROCESS_PAYMENT_COMMAND, MessageTypes.CONFIRM_SEAT_COMMAND);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aSeatHoldExpiredAndAPaymentCompletedAtTheSameMomentLeaveOneConsistentPath() {
        Order order = awaitingOrder();
        Callable<Boolean> expire = () -> processor.process(seatHoldExpired(order.getId()));
        Callable<Boolean> pay = () -> processor.process(paymentCompleted(order.getId()));

        ConcurrentRunner.runTogether(List.of(expire, pay));

        Order read = reload(order);
        long confirms = count(MessageTypes.CONFIRM_SEAT_COMMAND);
        long cancels = count(MessageTypes.CANCEL_PAYMENT_COMMAND);
        if (read.getStatus() == OrderStatus.CANCELLED) {
            assertSoftly(softly -> {
                softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.HOLD_EXPIRED);
                softly.assertThat(confirms).isZero();
                softly.assertThat(cancels).isGreaterThanOrEqualTo(1L);
            });
        } else {
            assertSoftly(softly -> {
                softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
                softly.assertThat(read.getPaymentCompletedAt()).isNotNull();
                softly.assertThat(confirms).isEqualTo(1L);
                softly.assertThat(cancels).isZero();
            });
        }
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoSeatHoldExpiredAtTheSameMomentCancelOnce() {
        Order order = awaitingOrder();
        Callable<Boolean> first = () -> processor.process(seatHoldExpired(order.getId()));
        Callable<Boolean> second = () -> processor.process(seatHoldExpired(order.getId()));

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(first, second));

        assertSoftly(softly -> {
            softly.assertThat(results).containsExactly(true, true);
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(2L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aSeatConfirmFailedAndASeatHoldExpiredAtTheSameMomentCancelOnceWithSeatLost() {
        Order order = paidOrder();
        Callable<Boolean> failed = () -> processor.process(seatConfirmFailed(order.getId()));
        Callable<Boolean> expire = () -> processor.process(seatHoldExpired(order.getId()));

        ConcurrentRunner.runTogether(List.of(failed, expire));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.SEAT_LOST);
            softly.assertThat(count(MessageTypes.CANCEL_PAYMENT_COMMAND)).isEqualTo(1L);
        });
    }

    private Order pendingOrder() {
        return orders.saveAndFlush(Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12"));
    }

    private Order awaiting() {
        Order order = Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
        order.awaitPayment(PRICE, DEADLINE);
        return order;
    }

    private Order awaitingOrder() {
        return orders.saveAndFlush(awaiting());
    }

    private Order paidOrder() {
        Order order = awaiting();
        order.markPaymentCompleted(Instant.parse("2026-12-17T10:15:10.123456Z"));
        return orders.saveAndFlush(order);
    }

    private Order confirmedOrder() {
        Order order = awaiting();
        order.confirm();
        return orders.saveAndFlush(order);
    }

    private Order reload(Order order) {
        return orders.findById(order.getId()).orElseThrow();
    }

    private long count(String type) {
        return types().stream().filter(type::equals).count();
    }

    private List<String> types() {
        return outboxRows().stream().map(row -> row.envelope().type()).toList();
    }

    private List<OutboxRow> outboxRows() {
        return jdbc.sql("""
                SELECT topic, message_key, CAST(payload AS text) AS payload
                FROM outbox_event ORDER BY created_at
                """)
            .query((resultSet, rowNumber) -> new OutboxRow(
                resultSet.getString("topic"),
                resultSet.getString("message_key"),
                codec.fromJson(resultSet.getString("payload"))))
            .list();
    }

    private Long inboxRows() {
        return jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();
    }

    private static MessageEnvelope<SeatHeld> seatHeld(UUID orderId) {
        return envelope(MessageTypes.SEAT_HELD,
            new SeatHeld(orderId, "evt-001", "A-12", PRICE, Instant.parse("2026-12-17T10:25:30.123Z")));
    }

    private static MessageEnvelope<SeatConfirmed> seatConfirmed(UUID orderId) {
        return envelope(MessageTypes.SEAT_CONFIRMED, new SeatConfirmed(orderId, "evt-001", "A-12"));
    }

    private static MessageEnvelope<SeatConfirmFailed> seatConfirmFailed(UUID orderId) {
        return envelope(MessageTypes.SEAT_CONFIRM_FAILED,
            new SeatConfirmFailed(orderId, "evt-001", "A-12", SeatConfirmFailed.SEAT_TAKEN));
    }

    private static MessageEnvelope<SeatHoldExpired> seatHoldExpired(UUID orderId) {
        return envelope(MessageTypes.SEAT_HOLD_EXPIRED, new SeatHoldExpired(orderId, "evt-001", "A-12"));
    }

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId) {
        return envelope(MessageTypes.PAYMENT_COMPLETED, new PaymentCompleted(orderId, orderId, PRICE));
    }

    private static <T> MessageEnvelope<T> envelope(String type, T payload) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, type, OCCURRED_AT, payload);
    }

    private record OutboxRow(String topic, String key, MessageEnvelope<?> envelope) {
    }
}
