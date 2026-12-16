package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ReleaseSeatCommand;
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
import java.util.stream.IntStream;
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
class UnresolvedPaymentFlowTest {

    private static final BigDecimal PRICE = new BigDecimal("49.9000");

    @Autowired
    private PaymentRetry retry;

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
    void cancelsAnOrderAfterTheThirdDeadline() {
        Order order = exhausted();

        int cancelled = retry.cancelUnresolvedOrders();

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(cancelled).isEqualTo(1);
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.PAYMENT_UNRESOLVED);
        });
    }

    @Test
    void writesBothCommandsWithTheOrderIdAsKey() {
        Order order = exhausted();

        retry.cancelUnresolvedOrders();

        List<OutboxRow> rows = outboxRows();
        assertSoftly(softly -> {
            softly.assertThat(rows).hasSize(2);
            softly.assertThat(rows).extracting(OutboxRow::key).containsOnly(order.getId().toString());
            softly.assertThat(rows).extracting(OutboxRow::topic)
                .containsExactlyInAnyOrder(Topics.INVENTORY_COMMANDS, Topics.PAYMENT_COMMANDS);
        });
    }

    @Test
    void writesTheRightPayloads() {
        Order order = exhausted();

        retry.cancelUnresolvedOrders();

        List<Object> payloads = outboxRows().stream().<Object>map(row -> row.envelope().payload()).toList();
        assertThat(payloads).containsExactlyInAnyOrder(
            new ReleaseSeatCommand(order.getId(), "evt-001", "A-12"),
            new CancelPaymentCommand(order.getId(), order.getId()));
    }

    @Test
    void bothCommandsCarryOneNewCorrelationId() {
        exhausted();

        retry.cancelUnresolvedOrders();

        List<String> ids = outboxRows().stream().map(row -> row.envelope().correlationId()).distinct().toList();
        assertThat(ids).hasSize(1).allSatisfy(id -> assertThat(UUID.fromString(id)).isNotNull());
    }

    @Test
    void theCancelledOrderKeepsItsAmountAndAttempts() {
        Order order = exhausted();

        retry.cancelUnresolvedOrders();

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
            softly.assertThat(read.getPaymentAttempts()).isEqualTo(3);
        });
    }

    @Test
    void anOrderWithTwoAttemptsIsNotCancelled() {
        Order order = awaiting(2, Instant.now().minusSeconds(30));

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isZero();
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void anOrderBeforeItsDeadlineIsNotCancelled() {
        Order order = awaiting(3, Instant.now().plusSeconds(60));

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isZero();
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aPaidOrderIsNotCancelled() {
        Order order = awaiting(3, Instant.now().minusSeconds(30));
        order.markPaymentCompleted(Instant.now().minusSeconds(40));
        orders.saveAndFlush(order);

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isZero();
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aConfirmedOrderIsNotTouched() {
        Order order = awaiting(3, Instant.now().minusSeconds(30));
        order.confirm();
        orders.saveAndFlush(order);

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isZero();
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aCancelledOrderIsNotTouched() {
        Order order = awaiting(3, Instant.now().minusSeconds(30));
        order.cancel(CancelReason.HOLD_EXPIRED);
        orders.saveAndFlush(order);

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isZero();
            softly.assertThat(reload(order).getCancelReason()).isEqualTo(CancelReason.HOLD_EXPIRED);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void theSecondRunDoesNotCancelAgain() {
        exhausted();
        retry.cancelUnresolvedOrders();

        int second = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(second).isZero();
            softly.assertThat(outboxRows()).hasSize(2);
        });
    }

    @Test
    void cancelsEveryUnresolvedOrder() {
        exhausted();
        exhausted();
        exhausted();

        int cancelled = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(cancelled).isEqualTo(3);
            softly.assertThat(outboxRows()).hasSize(6);
        });
    }

    @Test
    void cancelsAtMostFiftyOrdersInOneRun() {
        IntStream.range(0, 60).forEach(number -> exhausted());

        int cancelled = retry.cancelUnresolvedOrders();

        Long stillAwaiting = jdbc.sql("SELECT count(*) FROM orders WHERE status = 'AWAITING_PAYMENT'")
            .query(Long.class)
            .single();
        assertSoftly(softly -> {
            softly.assertThat(cancelled).isEqualTo(50);
            softly.assertThat(stillAwaiting).isEqualTo(10L);
        });
    }

    @Test
    void rollsTheCancelAndBothCommandsBackWithTheirTransaction() {
        Order order = exhausted();
        Consumer<TransactionStatus> cancelThenFail = status -> {
            retry.cancelUnresolvedOrders();
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(cancelThenFail));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void retriesTheOrdersWithFewerAttemptsAndCancelsTheOthers() {
        Order retried = awaiting(2, Instant.now().minusSeconds(30));
        Order unresolved = exhausted();

        int retryCount = retry.retryOverdueOrders();
        int cancelCount = retry.cancelUnresolvedOrders();

        assertSoftly(softly -> {
            softly.assertThat(retryCount).isEqualTo(1);
            softly.assertThat(cancelCount).isEqualTo(1);
            softly.assertThat(reload(retried).getPaymentAttempts()).isEqualTo(3);
            softly.assertThat(reload(retried).getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(reload(unresolved).getStatus()).isEqualTo(OrderStatus.CANCELLED);
        });
    }

    @Test
    void aLatePaymentCompletedAfterTheCancelSendsCancelPaymentCommandAgain() {
        Order order = exhausted();
        retry.cancelUnresolvedOrders();

        processor.process(paymentCompleted(order.getId()));

        List<OutboxRow> cancels = outboxRows().stream()
            .filter(row -> MessageTypes.CANCEL_PAYMENT_COMMAND.equals(row.envelope().type()))
            .toList();
        assertSoftly(softly -> {
            softly.assertThat(cancels).hasSize(2);
            softly.assertThat(cancels).allSatisfy(row ->
                assertThat(row.envelope().payload()).isEqualTo(new CancelPaymentCommand(order.getId(), order.getId())));
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CANCELLED);
        });
    }

    @Test
    void aLatePaymentCompletedAfterTheCancelSendsNoConfirmSeatCommand() {
        Order order = exhausted();
        retry.cancelUnresolvedOrders();

        processor.process(paymentCompleted(order.getId()));

        long confirms = outboxRows().stream()
            .filter(row -> MessageTypes.CONFIRM_SEAT_COMMAND.equals(row.envelope().type()))
            .count();
        assertThat(confirms).isZero();
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoRunsAtTheSameMomentCancelAnOrderOnce() {
        Order order = exhausted();
        Callable<Integer> run = retry::cancelUnresolvedOrders;

        List<Integer> results = ConcurrentRunner.runTogether(List.of(run, run));

        assertSoftly(softly -> {
            softly.assertThat(results.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(outboxRows()).hasSize(2);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aCompletedPaymentAndARunAtTheSameMomentLeaveOneConsistentPath() {
        Order order = exhausted();
        Callable<Object> run = () -> retry.cancelUnresolvedOrders();
        Callable<Object> pay = () -> processor.process(paymentCompleted(order.getId()));

        ConcurrentRunner.runTogether(List.of(run, pay));

        Order read = reload(order);
        long confirms = count(MessageTypes.CONFIRM_SEAT_COMMAND);
        long releases = count(MessageTypes.RELEASE_SEAT_COMMAND);
        long cancels = count(MessageTypes.CANCEL_PAYMENT_COMMAND);
        if (read.getStatus() == OrderStatus.CANCELLED) {
            assertSoftly(softly -> {
                softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.PAYMENT_UNRESOLVED);
                softly.assertThat(confirms).isZero();
                softly.assertThat(releases).isEqualTo(1L);
                softly.assertThat(cancels).isGreaterThanOrEqualTo(1L);
            });
        } else {
            assertSoftly(softly -> {
                softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
                softly.assertThat(read.getPaymentCompletedAt()).isNotNull();
                softly.assertThat(confirms).isEqualTo(1L);
                softly.assertThat(releases).isZero();
                softly.assertThat(cancels).isZero();
            });
        }
    }

    private Order exhausted() {
        return awaiting(3, Instant.now().minusSeconds(30));
    }

    private Order awaiting(int attempts, Instant deadline) {
        Order order = Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
        order.awaitPayment(PRICE, deadline);
        for (int attempt = 2; attempt <= attempts; attempt++) {
            order.retryPayment(deadline);
        }
        return orders.saveAndFlush(order);
    }

    private Order reload(Order order) {
        return orders.findById(order.getId()).orElseThrow();
    }

    private long count(String type) {
        return outboxRows().stream().filter(row -> type.equals(row.envelope().type())).count();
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

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-test", MessageTypes.PAYMENT_COMPLETED,
            Instant.parse("2026-12-16T10:15:30.123Z"), new PaymentCompleted(orderId, orderId, PRICE));
    }

    private record OutboxRow(String topic, String key, MessageEnvelope<?> envelope) {
    }
}
