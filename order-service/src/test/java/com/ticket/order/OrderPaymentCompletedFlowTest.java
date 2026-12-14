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
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.repository.OrderRepository;
import com.ticket.order.service.InboxProcessor;
import com.ticket.order.service.UnknownOrderException;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OrderPaymentCompletedFlowTest {

    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final String CORRELATION_ID = "c-7f3a91";
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-14T10:15:30.123Z");
    private static final Instant DEADLINE = Instant.parse("2026-12-14T10:16:00Z");
    private static final Instant MARK = Instant.parse("2026-12-14T10:15:10.123456Z");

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
    void recordsTheMarkOnPaymentCompleted() {
        Order order = awaitingOrder();

        processor.process(paymentCompleted(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getPaymentCompletedAt()).isNotNull();
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        });
    }

    @Test
    void sendsOneConfirmSeatCommandOnPaymentCompleted() {
        Order order = awaitingOrder();

        processor.process(paymentCompleted(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.INVENTORY_COMMANDS);
            assertThat(row.key()).isEqualTo(order.getId().toString());
            assertThat(row.envelope().payload()).isEqualTo(new ConfirmSeatCommand(order.getId(), "evt-001", "A-12"));
        });
    }

    @Test
    void aSecondPaymentCompletedWithAnotherMessageIdSendsNothing() {
        Order order = awaitingOrder();
        processor.process(paymentCompleted(order.getId()));

        processor.process(paymentCompleted(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(2L);
        });
    }

    @Test
    void aSecondPaymentCompletedKeepsTheFirstMark() {
        Order order = awaitingOrder();
        processor.process(paymentCompleted(order.getId()));
        Instant first = reload(order).getPaymentCompletedAt();

        processor.process(paymentCompleted(order.getId()));

        assertThat(reload(order).getPaymentCompletedAt()).isEqualTo(first);
    }

    @Test
    void theSamePaymentCompletedTwiceHasOneEffect() {
        Order order = awaitingOrder();
        MessageEnvelope<PaymentCompleted> message = paymentCompleted(order.getId());
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void aPaymentCompletedForACancelledOrderSendsCancelPaymentCommand() {
        Order order = cancelledOrder();

        processor.process(paymentCompleted(order.getId()));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.PAYMENT_COMMANDS);
            assertThat(row.key()).isEqualTo(order.getId().toString());
            assertThat(row.envelope().type()).isEqualTo(MessageTypes.CANCEL_PAYMENT_COMMAND);
            assertThat(row.envelope().payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId()));
            assertThat(row.envelope().correlationId()).isEqualTo(CORRELATION_ID);
        });
    }

    @Test
    void aPaymentCompletedForACancelledOrderChangesNothing() {
        Order order = cancelledOrder();
        Long version = order.getVersion();

        processor.process(paymentCompleted(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getVersion()).isEqualTo(version);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void aPaymentCompletedForAConfirmedOrderSendsNothing() {
        Order order = confirmedOrder();

        processor.process(paymentCompleted(order.getId()));

        assertSoftly(softly -> {
            softly.assertThat(outboxRows()).isEmpty();
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(inboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void aPaymentCancelledIsProcessedWithoutAnError() {
        Order order = awaitingOrder();

        boolean handled = processor.process(paymentCancelled(order.getId()));

        assertThat(handled).isTrue();
    }

    @Test
    void aPaymentCancelledChangesNothing() {
        Order order = awaitingOrder();
        Long version = order.getVersion();

        processor.process(paymentCancelled(order.getId()));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(read.getVersion()).isEqualTo(version);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aPaymentCancelledForAnUnknownOrderThrows() {
        UUID unknown = UUID.randomUUID();
        MessageEnvelope<PaymentCancelled> message = paymentCancelled(unknown);

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(UnknownOrderException.class)
            .hasMessage("Unknown order " + unknown);
    }

    @Test
    void aPaymentCancelledForAnUnknownOrderLeavesNoInboxRow() {
        MessageEnvelope<PaymentCancelled> message = paymentCancelled(UUID.randomUUID());
        catchThrowable(() -> processor.process(message));

        Long rows = inboxRows();

        assertThat(rows).isZero();
    }

    @Test
    void theDatabaseRejectsAMarkOnAPendingOrder() {
        Order order = orders.saveAndFlush(pending());

        assertThatThrownBy(() -> jdbc.sql("UPDATE orders SET payment_completed_at = now() WHERE id = :id")
            .param("id", order.getId())
            .update())
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void theDatabaseAcceptsAMarkOnACancelledOrder() {
        Order order = awaiting();
        order.markPaymentCompleted(MARK);
        order.cancel(CancelReason.SEAT_LOST);
        orders.saveAndFlush(order);

        Order read = reload(order);

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getPaymentCompletedAt()).isEqualTo(MARK);
        });
    }

    @Test
    void rollsTheMarkAndTheCommandBackWhenAnExceptionFollows() {
        Order order = awaitingOrder();
        Long version = order.getVersion();
        MessageEnvelope<PaymentCompleted> message = paymentCompleted(order.getId());
        Consumer<TransactionStatus> processThenFail = status -> {
            processor.process(message);
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(processThenFail));

        Order read = reload(order);

        assertSoftly(softly -> {
            softly.assertThat(read.getPaymentCompletedAt()).isNull();
            softly.assertThat(read.getVersion()).isEqualTo(version);
            softly.assertThat(outboxRows()).isEmpty();
            softly.assertThat(inboxRows()).isZero();
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoPaymentCompletedAtTheSameMomentSendOneConfirmSeatCommand() {
        Order order = awaitingOrder();
        Callable<Boolean> first = () -> processor.process(paymentCompleted(order.getId()));
        Callable<Boolean> second = () -> processor.process(paymentCompleted(order.getId()));

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(first, second));

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(results).containsExactly(true, true);
            softly.assertThat(outboxRows()).hasSize(1);
            softly.assertThat(inboxRows()).isEqualTo(2L);
            softly.assertThat(read.getPaymentCompletedAt()).isNotNull();
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        });
    }

    private Order awaitingOrder() {
        return orders.saveAndFlush(awaiting());
    }

    private Order cancelledOrder() {
        Order order = awaiting();
        order.cancel(CancelReason.PAYMENT_UNRESOLVED);
        return orders.saveAndFlush(order);
    }

    private Order confirmedOrder() {
        Order order = awaiting();
        order.confirm();
        return orders.saveAndFlush(order);
    }

    private static Order pending() {
        return Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
    }

    private static Order awaiting() {
        Order order = pending();
        order.awaitPayment(PRICE, DEADLINE);
        return order;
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

    private Long inboxRows() {
        return jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();
    }

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, MessageTypes.PAYMENT_COMPLETED, OCCURRED_AT,
            new PaymentCompleted(orderId, orderId, PRICE));
    }

    private static MessageEnvelope<PaymentCancelled> paymentCancelled(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, MessageTypes.PAYMENT_CANCELLED, OCCURRED_AT,
            new PaymentCancelled(orderId, orderId, PaymentCancelled.REFUNDED));
    }

    private record OutboxRow(String topic, String key, MessageEnvelope<?> envelope) {
    }
}
