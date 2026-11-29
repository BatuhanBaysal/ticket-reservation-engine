package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.repository.OrderRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OrderTableTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant DEADLINE = Instant.parse("2026-11-29T10:15:30.123456Z");

    @Autowired
    private OrderRepository repository;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void emptyTheTable() {
        jdbc.sql("DELETE FROM orders").update();
    }

    static Stream<Arguments> invalidRows() {
        return Stream.of(
            row("PENDING with an amount", "PENDING", AMOUNT, null, 0),
            row("PENDING with a reason", "PENDING", null, "SEAT_LOST", 0),
            row("AWAITING_PAYMENT without an amount", "AWAITING_PAYMENT", null, null, 1),
            row("AWAITING_PAYMENT with a reason", "AWAITING_PAYMENT", AMOUNT, "SEAT_LOST", 1),
            row("CONFIRMED without an amount", "CONFIRMED", null, null, 1),
            row("CONFIRMED with a reason", "CONFIRMED", AMOUNT, "SEAT_LOST", 1),
            row("CANCELLED without a reason", "CANCELLED", null, null, 0),
            row("CANCELLED with an unknown reason", "CANCELLED", null, "BORED", 0),
            row("an unknown status", "BLOCKED", null, null, 0),
            row("an amount of zero", "AWAITING_PAYMENT", BigDecimal.ZERO, null, 1),
            row("negative payment attempts", "PENDING", null, null, -1));
    }

    @Test
    void storesAPendingOrderAndReadsItBack() {
        repository.saveAndFlush(Order.pending("key-1", "cust-1", "evt-001", "A-12"));

        Order read = repository.findByIdempotencyKey("key-1").orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(read.getCustomerId()).isEqualTo("cust-1");
            softly.assertThat(read.getEventId()).isEqualTo("evt-001");
            softly.assertThat(read.getSeatId()).isEqualTo("A-12");
            softly.assertThat(read.getAmount()).isNull();
            softly.assertThat(read.getCancelReason()).isNull();
            softly.assertThat(read.getPaymentAttempts()).isZero();
        });
    }

    @Test
    void storesAnOrderThatAwaitsPayment() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        order.awaitPayment(AMOUNT, DEADLINE);
        repository.saveAndFlush(order);

        Order read = repository.findByIdempotencyKey("key-1").orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
            softly.assertThat(read.getPaymentDeadline()).isEqualTo(DEADLINE);
            softly.assertThat(read.getPaymentAttempts()).isEqualTo(1);
        });
    }

    @Test
    void storesAConfirmedOrder() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        order.awaitPayment(AMOUNT, DEADLINE);
        order.confirm();
        repository.saveAndFlush(order);

        Order read = repository.findByIdempotencyKey("key-1").orElseThrow();

        assertThat(read.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void storesACancelledOrderWithItsReason() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        order.cancel(CancelReason.SEAT_UNAVAILABLE);
        repository.saveAndFlush(order);

        Order read = repository.findByIdempotencyKey("key-1").orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.SEAT_UNAVAILABLE);
        });
    }

    @Test
    void storesACancelledOrderThatAwaitedPayment() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        order.awaitPayment(AMOUNT, DEADLINE);
        order.cancel(CancelReason.PAYMENT_DECLINED);
        repository.saveAndFlush(order);

        Order read = repository.findByIdempotencyKey("key-1").orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
            softly.assertThat(read.getCancelReason()).isEqualTo(CancelReason.PAYMENT_DECLINED);
        });
    }

    @Test
    void findsAnOrderByItsIdempotencyKey() {
        Order saved = repository.saveAndFlush(Order.pending("key-1", "cust-1", "evt-001", "A-12"));

        Order read = repository.findByIdempotencyKey("key-1").orElseThrow();

        assertThat(read.getId()).isEqualTo(saved.getId());
    }

    @Test
    void findsNothingForAnUnknownIdempotencyKey() {
        assertThat(repository.findByIdempotencyKey("unknown")).isEmpty();
    }

    @Test
    void rejectsASecondOrderWithTheSameIdempotencyKey() {
        repository.saveAndFlush(Order.pending("key-1", "cust-1", "evt-001", "A-12"));
        Order second = Order.pending("key-1", "cust-2", "evt-002", "B-1");

        assertThatThrownBy(() -> repository.saveAndFlush(second))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void startsTheVersionAtZero() {
        Order saved = repository.saveAndFlush(Order.pending("key-1", "cust-1", "evt-001", "A-12"));

        assertThat(saved.getVersion()).isZero();
    }

    @Test
    void changesTheVersionWhenTheEntityIsUpdated() {
        Order saved = repository.saveAndFlush(Order.pending("key-1", "cust-1", "evt-001", "A-12"));
        saved.awaitPayment(AMOUNT, DEADLINE);

        Order updated = repository.saveAndFlush(saved);

        Long stored = jdbc.sql("SELECT version FROM orders WHERE idempotency_key = :key")
            .param("key", "key-1")
            .query(Long.class)
            .single();
        assertSoftly(softly -> {
            softly.assertThat(updated.getVersion()).isEqualTo(1L);
            softly.assertThat(stored).isEqualTo(1L);
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRows")
    void rejectsAnInvalidCombination(String status, BigDecimal amount, String reason, int attempts) {
        assertThatThrownBy(() -> insertOrder(status, amount, reason, attempts))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insertOrder(String status, BigDecimal amount, String reason, int attempts) {
        jdbc.sql("""
                INSERT INTO orders (id, idempotency_key, customer_id, event_id, seat_id,
                                    amount, status, cancel_reason, payment_attempts)
                VALUES (:id, :key, 'cust-1', 'evt-001', 'A-12',
                        CAST(:amount AS numeric), :status, CAST(:reason AS varchar), :attempts)
                """)
            .param("id", UUID.randomUUID())
            .param("key", "key-" + UUID.randomUUID())
            .param("amount", amount)
            .param("status", status)
            .param("reason", reason)
            .param("attempts", attempts)
            .update();
    }

    private static Arguments row(String name, String status, BigDecimal amount, String reason, int attempts) {
        return Arguments.of(Named.of(name, status), amount, reason, attempts);
    }
}
