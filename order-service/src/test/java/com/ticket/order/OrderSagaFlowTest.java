package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ConfirmSeatCommand;
import com.ticket.events.inventory.ReleaseSeatCommand;
import com.ticket.events.inventory.SeatConfirmed;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.events.inventory.SeatHoldExpired;
import com.ticket.events.inventory.SeatHoldRejected;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.repository.OrderRepository;
import com.ticket.order.service.InboxProcessor;
import com.ticket.order.service.UnknownOrderException;
import com.ticket.order.service.UnsupportedMessageException;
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
class OrderSagaFlowTest {

    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final String CORRELATION_ID = "c-7f3a91";
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-02T10:15:30.123Z");

    @Autowired
    private InboxProcessor processor;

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
    void movesAPendingOrderToAwaitingPaymentOnSeatHeld() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
            softly.assertThat(read.getPaymentAttempts()).isEqualTo(1);
        });
    }

    @Test
    void storesThePaymentDeadlineAboutThirtySecondsAhead() {
        Order order = pendingOrder();
        Instant before = Instant.now();

        processor.process(seatHeld(order.getId()));

        Instant after = Instant.now();
        assertThat(reload(order).getPaymentDeadline())
            .isBetween(before.plusSeconds(29), after.plusSeconds(31));
    }

    @Test
    void writesProcessPaymentCommandOnSeatHeld() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.PAYMENT_COMMANDS);
            assertThat(row.key()).isEqualTo(order.getId().toString());
            assertThat(row.envelope().type()).isEqualTo(MessageTypes.PROCESS_PAYMENT_COMMAND);
            assertThat(row.envelope().payload())
                .isEqualTo(new ProcessPaymentCommand(order.getId(), order.getId(), PRICE));
        });
    }

    @Test
    void keepsTheCorrelationIdOfSeatHeldInTheCommand() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row ->
            assertThat(row.envelope().correlationId()).isEqualTo(CORRELATION_ID));
    }

    @Test
    void writesConfirmSeatCommandOnPaymentCompleted() {
        Order order = awaitingPaymentOrder();

        processor.process(paymentCompleted(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.INVENTORY_COMMANDS);
            assertThat(row.envelope().payload())
                .isEqualTo(new ConfirmSeatCommand(order.getId(), "evt-001", "A-12"));
        });
    }

    @Test
    void keepsTheOrderAwaitingPaymentOnPaymentCompleted() {
        Order order = awaitingPaymentOrder();

        processor.process(paymentCompleted(order.getId()));

        assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
    }

    @Test
    void cancelsTheOrderOnPaymentDeclined() {
        Order order = awaitingPaymentOrder();

        processor.process(paymentDeclined(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.PAYMENT_DECLINED);
        });
    }

    @Test
    void writesReleaseSeatCommandOnPaymentDeclined() {
        Order order = awaitingPaymentOrder();

        processor.process(paymentDeclined(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.INVENTORY_COMMANDS);
            assertThat(row.envelope().payload())
                .isEqualTo(new ReleaseSeatCommand(order.getId(), "evt-001", "A-12"));
        });
    }

    @Test
    void confirmsTheOrderOnSeatConfirmed() {
        Order order = awaitingPaymentOrder();

        processor.process(seatConfirmed(order.getId()));

        assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void cancelsTheOrderOnSeatHoldRejected() {
        Order order = pendingOrder();

        processor.process(seatHoldRejected(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.SEAT_UNAVAILABLE);
        });
    }

    @Test
    void writesNoCommandOnSeatHoldRejected() {
        Order order = pendingOrder();

        processor.process(seatHoldRejected(order.getId()));

        assertThat(outboxRows()).isEmpty();
    }

    @Test
    void walksTheHappyPath() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));
        processor.process(paymentCompleted(order.getId()));
        processor.process(seatConfirmed(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(commandTypes()).containsExactly(
                MessageTypes.PROCESS_PAYMENT_COMMAND, MessageTypes.CONFIRM_SEAT_COMMAND);
        });
    }

    @Test
    void walksTheDeclinedPath() {
        Order order = pendingOrder();

        processor.process(seatHeld(order.getId()));
        processor.process(paymentDeclined(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.PAYMENT_DECLINED);
            softly.assertThat(commandTypes()).containsExactly(
                MessageTypes.PROCESS_PAYMENT_COMMAND, MessageTypes.RELEASE_SEAT_COMMAND);
        });
    }

    @Test
    void walksTheRejectedPath() {
        Order order = pendingOrder();

        processor.process(seatHoldRejected(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.SEAT_UNAVAILABLE);
            softly.assertThat(commandTypes()).isEmpty();
        });
    }

    @Test
    void handlesTheSameSeatHeldTwiceOnce() {
        Order order = pendingOrder();
        MessageEnvelope<SeatHeld> message = seatHeld(order.getId());
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(reload(order).getVersion()).isEqualTo(1L);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void handlesTheSamePaymentCompletedTwiceOnce() {
        Order order = awaitingPaymentOrder();
        MessageEnvelope<PaymentCompleted> message = paymentCompleted(order.getId());
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void handlesTheSamePaymentDeclinedTwiceOnce() {
        Order order = awaitingPaymentOrder();
        MessageEnvelope<PaymentDeclined> message = paymentDeclined(order.getId());
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void handlingTheSameSeatHeldAtTheSameMomentHasOneEffect() {
        Order order = pendingOrder();
        MessageEnvelope<SeatHeld> message = seatHeld(order.getId());
        Callable<Boolean> process = () -> processor.process(message);

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(process, process));

        assertSoftly(softly -> {
            softly.assertThat(results).containsExactlyInAnyOrder(true, false);
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(1L);
            softly.assertThat(reload(order).getVersion()).isEqualTo(1L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aSeatHeldAndAPaymentDeclinedAtTheSameMomentLeaveAConsistentOrder() {
        Order order = pendingOrder();
        Callable<Boolean> held = () -> processor.process(seatHeld(order.getId()));
        Callable<Boolean> declined = () -> processor.process(paymentDeclined(order.getId()));

        ConcurrentRunner.runTogether(List.of(held, declined));

        OrderStatus status = reload(order).getStatus();
        List<String> expected = status == OrderStatus.CANCELLED
            ? List.of(MessageTypes.PROCESS_PAYMENT_COMMAND, MessageTypes.RELEASE_SEAT_COMMAND)
            : List.of(MessageTypes.PROCESS_PAYMENT_COMMAND);
        assertSoftly(softly -> {
            softly.assertThat(status).isIn(OrderStatus.AWAITING_PAYMENT, OrderStatus.CANCELLED);
            softly.assertThat(commandTypes()).containsExactlyInAnyOrderElementsOf(expected);
        });
    }

    @Test
    void ignoresAPaymentDeclinedForAPendingOrder() {
        Order order = pendingOrder();

        processor.process(paymentDeclined(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(outboxRows()).isEmpty();
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void ignoresASecondSeatHeldWithAnotherMessageId() {
        Order order = pendingOrder();
        processor.process(seatHeld(order.getId()));

        processor.process(seatHeld(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(reload(order).getVersion()).isEqualTo(1L);
            softly.assertThat(inboxRows()).isEqualTo(2L);
        });
    }

    @Test
    void throwsForAnUnknownOrder() {
        UUID unknownOrderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> message = seatHeld(unknownOrderId);

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(UnknownOrderException.class)
            .hasMessage("Unknown order " + unknownOrderId);
    }

    @Test
    void leavesNoInboxRowForAnUnknownOrder() {
        MessageEnvelope<SeatHeld> message = seatHeld(UUID.randomUUID());
        catchThrowable(() -> processor.process(message));

        Long rows = inboxRows();

        assertThat(rows).isZero();
    }

    @Test
    void writesNoCommandForAnUnknownOrder() {
        MessageEnvelope<SeatHeld> message = seatHeld(UUID.randomUUID());
        catchThrowable(() -> processor.process(message));

        List<OutboxRow> rows = outboxRows();

        assertThat(rows).isEmpty();
    }

    @Test
    void throwsForAPayloadItDoesNotHandle() {
        Order order = pendingOrder();
        MessageEnvelope<SeatHoldExpired> message = envelope(MessageTypes.SEAT_HOLD_EXPIRED,
            new SeatHoldExpired(order.getId(), "evt-001", "A-12"));

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(UnsupportedMessageException.class)
            .hasMessageContaining(MessageTypes.SEAT_HOLD_EXPIRED);
    }

    @Test
    void leavesNoInboxRowForAPayloadItDoesNotHandle() {
        Order order = pendingOrder();
        MessageEnvelope<SeatHoldExpired> message = envelope(MessageTypes.SEAT_HOLD_EXPIRED,
            new SeatHoldExpired(order.getId(), "evt-001", "A-12"));
        catchThrowable(() -> processor.process(message));

        Long rows = inboxRows();

        assertThat(rows).isZero();
    }

    @Test
    void rollsTheOrderTheCommandAndTheInboxRowBackWhenAnExceptionFollows() {
        Order order = pendingOrder();
        MessageEnvelope<SeatHeld> message = seatHeld(order.getId());
        Consumer<TransactionStatus> processThenFail = status -> {
            processor.process(message);
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(processThenFail));

        Order read = reload(order);

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(read.getVersion()).isZero();
            softly.assertThat(outboxRows()).isEmpty();
            softly.assertThat(inboxRows()).isZero();
        });
    }

    private Order pendingOrder() {
        return orders.saveAndFlush(Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12"));
    }

    private Order awaitingPaymentOrder() {
        Order order = pendingOrder();
        order.awaitPayment(PRICE, Instant.parse("2026-12-02T10:16:00Z"));
        return orders.saveAndFlush(order);
    }

    private Order reload(Order order) {
        return orders.findById(order.getId()).orElseThrow();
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

    private List<String> commandTypes() {
        return outboxRows().stream().map(row -> row.envelope().type()).toList();
    }

    private Long inboxRows() {
        return jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();
    }

    private static MessageEnvelope<SeatHeld> seatHeld(UUID orderId) {
        return envelope(MessageTypes.SEAT_HELD,
            new SeatHeld(orderId, "evt-001", "A-12", PRICE, Instant.parse("2026-12-02T10:25:30.123Z")));
    }

    private static MessageEnvelope<SeatHoldRejected> seatHoldRejected(UUID orderId) {
        return envelope(MessageTypes.SEAT_HOLD_REJECTED,
            new SeatHoldRejected(orderId, "evt-001", "A-12", SeatHoldRejected.SEAT_UNAVAILABLE));
    }

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId) {
        return envelope(MessageTypes.PAYMENT_COMPLETED, new PaymentCompleted(orderId, orderId, PRICE));
    }

    private static MessageEnvelope<PaymentDeclined> paymentDeclined(UUID orderId) {
        return envelope(MessageTypes.PAYMENT_DECLINED, new PaymentDeclined(orderId, orderId, "CARD_DECLINED"));
    }

    private static MessageEnvelope<SeatConfirmed> seatConfirmed(UUID orderId) {
        return envelope(MessageTypes.SEAT_CONFIRMED, new SeatConfirmed(orderId, "evt-001", "A-12"));
    }

    private static <T> MessageEnvelope<T> envelope(String type, T payload) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, type, OCCURRED_AT, payload);
    }

    private record OutboxRow(String topic, String key, MessageEnvelope<?> envelope) {
    }
}
