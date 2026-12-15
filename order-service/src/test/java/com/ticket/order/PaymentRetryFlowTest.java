package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.ProcessPaymentCommand;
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
class PaymentRetryFlowTest {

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
    void retriesAnOrderPastItsDeadline() {
        Order order = due(1);
        Instant before = Instant.now();

        int retried = retry.retryOverdueOrders();

        Instant after = Instant.now();
        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(retried).isEqualTo(1);
            softly.assertThat(read.getPaymentAttempts()).isEqualTo(2);
            softly.assertThat(read.getPaymentDeadline()).isBetween(before.plusSeconds(29), after.plusSeconds(31));
        });
    }

    @Test
    void sendsTheSameProcessPaymentCommand() {
        Order order = due(1);

        retry.retryOverdueOrders();

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.PAYMENT_COMMANDS);
            assertThat(row.key()).isEqualTo(order.getId().toString());
            assertThat(row.envelope().type()).isEqualTo(MessageTypes.PROCESS_PAYMENT_COMMAND);
            assertThat(row.envelope().payload())
                .isEqualTo(new ProcessPaymentCommand(order.getId(), order.getId(), PRICE));
            assertThat(row.envelope().correlationId()).isNotBlank();
        });
    }

    @Test
    void anOrderWithTwoAttemptsGetsItsThirdAttempt() {
        Order order = due(2);

        retry.retryOverdueOrders();

        assertThat(reload(order).getPaymentAttempts()).isEqualTo(3);
    }

    @Test
    void anOrderWithThreeAttemptsIsNotRetried() {
        Order order = due(3);

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isZero();
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(3);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void anOrderBeforeItsDeadlineIsNotTouched() {
        Order order = awaiting(Instant.now().plusSeconds(60));
        orders.saveAndFlush(order);

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isZero();
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(1);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aPaidOrderIsNotTouched() {
        Order order = awaiting(Instant.now().minusSeconds(30));
        order.markPaymentCompleted(Instant.now().minusSeconds(20));
        orders.saveAndFlush(order);

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isZero();
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(1);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aConfirmedOrderIsNotTouched() {
        Order order = awaiting(Instant.now().minusSeconds(30));
        order.confirm();
        orders.saveAndFlush(order);

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isZero();
            softly.assertThat(reload(order).getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aCancelledOrderIsNotTouched() {
        Order order = awaiting(Instant.now().minusSeconds(30));
        order.cancel(CancelReason.HOLD_EXPIRED);
        orders.saveAndFlush(order);

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isZero();
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(1);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void theSecondRunDoesNotRetryAgain() {
        Order order = due(1);
        retry.retryOverdueOrders();

        int second = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(second).isZero();
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(2);
            softly.assertThat(outboxRows()).hasSize(1);
        });
    }

    @Test
    void retriesEveryDueOrder() {
        due(1);
        due(1);
        due(2);

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isEqualTo(3);
            softly.assertThat(outboxRows()).hasSize(3);
        });
    }

    @Test
    void retriesAtMostFiftyOrdersInOneRun() {
        IntStream.range(0, 60).forEach(number -> due(1));

        int retried = retry.retryOverdueOrders();

        Long untouched = jdbc.sql("SELECT count(*) FROM orders WHERE payment_attempts = 1").query(Long.class).single();
        assertSoftly(softly -> {
            softly.assertThat(retried).isEqualTo(50);
            softly.assertThat(untouched).isEqualTo(10L);
        });
    }

    @Test
    void createsThePartialIndex() {
        String definition = jdbc.sql("""
                SELECT indexdef FROM pg_indexes
                WHERE tablename = 'orders' AND indexname = 'idx_orders_payment_deadline'
                """)
            .query(String.class)
            .single();

        assertThat(definition).contains("(payment_deadline)").contains("AWAITING_PAYMENT");
    }

    @Test
    void rollsTheRetryBackWithItsTransaction() {
        Order order = due(1);
        Consumer<TransactionStatus> retryThenFail = status -> {
            retry.retryOverdueOrders();
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(retryThenFail));

        assertSoftly(softly -> {
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(1);
            softly.assertThat(outboxRows()).isEmpty();
        });
    }

    @Test
    void aCompletedPaymentStopsTheRetry() {
        Order order = due(1);
        processor.process(paymentCompleted(order.getId()));

        int retried = retry.retryOverdueOrders();

        assertSoftly(softly -> {
            softly.assertThat(retried).isZero();
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(1);
            softly.assertThat(outboxRows()).singleElement().satisfies(row ->
                assertThat(row.envelope().type()).isEqualTo(MessageTypes.CONFIRM_SEAT_COMMAND));
        });
    }

    @Test
    void keepsTheStateAndTheAmountOfARetriedOrder() {
        Order order = due(1);

        retry.retryOverdueOrders();

        Order read = reload(order);
        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoRunsAtTheSameMomentRetryAnOrderOnce() {
        Order order = due(1);
        Callable<Integer> run = retry::retryOverdueOrders;

        List<Integer> results = ConcurrentRunner.runTogether(List.of(run, run));

        assertSoftly(softly -> {
            softly.assertThat(results.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
            softly.assertThat(reload(order).getPaymentAttempts()).isEqualTo(2);
            softly.assertThat(outboxRows()).hasSize(1);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aCompletedPaymentAndARunAtTheSameMomentLeaveOneConsistentPath() {
        Order order = due(1);
        Callable<Object> run = () -> retry.retryOverdueOrders();
        Callable<Object> pay = () -> processor.process(paymentCompleted(order.getId()));

        ConcurrentRunner.runTogether(List.of(run, pay));

        Order read = reload(order);
        long confirms = outboxRows().stream()
            .filter(row -> MessageTypes.CONFIRM_SEAT_COMMAND.equals(row.envelope().type()))
            .count();
        long retries = outboxRows().stream()
            .filter(row -> MessageTypes.PROCESS_PAYMENT_COMMAND.equals(row.envelope().type()))
            .count();
        assertSoftly(softly -> {
            softly.assertThat(read.getPaymentCompletedAt()).isNotNull();
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(confirms).isEqualTo(1L);
            softly.assertThat(retries).isLessThanOrEqualTo(1L);
            softly.assertThat(read.getPaymentAttempts()).isEqualTo(1 + (int) retries);
        });
    }

    private Order due(int attempts) {
        Order order = awaiting(Instant.now().minusSeconds(30));
        for (int attempt = 2; attempt <= attempts; attempt++) {
            order.retryPayment(Instant.now().minusSeconds(20));
        }
        return orders.saveAndFlush(order);
    }

    private static Order awaiting(Instant deadline) {
        Order order = Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
        order.awaitPayment(PRICE, deadline);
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

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-test", MessageTypes.PAYMENT_COMPLETED,
            Instant.parse("2026-12-15T10:15:30.123Z"), new PaymentCompleted(orderId, orderId, PRICE));
    }

    private record OutboxRow(String topic, String key, MessageEnvelope<?> envelope) {
    }
}
