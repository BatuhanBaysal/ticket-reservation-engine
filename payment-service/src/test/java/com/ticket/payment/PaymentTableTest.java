package com.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.payment.domain.Payment;
import com.ticket.payment.domain.PaymentStatus;
import com.ticket.payment.repository.PaymentRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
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
class PaymentTableTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant CREATED = Instant.parse("2026-12-08T10:15:30.123456Z");
    private static final Instant LATER = Instant.parse("2026-12-08T10:15:35.654321Z");

    @Autowired
    private PaymentRepository repository;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void emptyTheTable() {
        jdbc.sql("DELETE FROM payment").update();
    }

    static Stream<Arguments> invalidRows() {
        return Stream.of(
            Arguments.of("CHARGED without an amount", "CHARGED", null),
            Arguments.of("CHARGED with an amount of zero", "CHARGED", BigDecimal.ZERO),
            Arguments.of("DECLINED without an amount", "DECLINED", null),
            Arguments.of("REFUNDED without an amount", "REFUNDED", null),
            Arguments.of("REFUNDED with a negative amount", "REFUNDED", new BigDecimal("-1")),
            Arguments.of("CANCELLED with an amount", "CANCELLED", AMOUNT),
            Arguments.of("an unknown status", "BLOCKED", AMOUNT),
            Arguments.of("no status", null, AMOUNT));
    }

    @Test
    void storesAChargedPaymentAndReadsItBack() {
        UUID requestId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        repository.saveAndFlush(Payment.charged(requestId, orderId, AMOUNT, CREATED));

        Payment read = repository.findByPaymentRequestId(requestId).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(PaymentStatus.CHARGED);
            softly.assertThat(read.getPaymentRequestId()).isEqualTo(requestId);
            softly.assertThat(read.getOrderId()).isEqualTo(orderId);
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
            softly.assertThat(read.getVersion()).isZero();
        });
    }

    @Test
    void storesADeclinedPayment() {
        UUID requestId = UUID.randomUUID();
        repository.saveAndFlush(Payment.declined(requestId, UUID.randomUUID(), AMOUNT, CREATED));

        Payment read = repository.findByPaymentRequestId(requestId).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(PaymentStatus.DECLINED);
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void storesACancelledPaymentWithoutAnAmount() {
        UUID requestId = UUID.randomUUID();
        repository.saveAndFlush(Payment.cancelled(requestId, UUID.randomUUID(), CREATED));

        Payment read = repository.findByPaymentRequestId(requestId).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            softly.assertThat(read.getAmount()).isNull();
        });
    }

    @Test
    void storesARefundedPayment() {
        UUID requestId = UUID.randomUUID();
        Payment payment = Payment.charged(requestId, UUID.randomUUID(), AMOUNT, CREATED);
        payment.refund(LATER);
        repository.saveAndFlush(payment);

        Payment read = repository.findByPaymentRequestId(requestId).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(read.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void storesTheTimestamps() {
        UUID requestId = UUID.randomUUID();
        Payment payment = Payment.charged(requestId, UUID.randomUUID(), AMOUNT, CREATED);
        payment.refund(LATER);
        repository.saveAndFlush(payment);

        Payment read = repository.findByPaymentRequestId(requestId).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(read.getCreatedAt()).isEqualTo(CREATED);
            softly.assertThat(read.getUpdatedAt()).isEqualTo(LATER);
        });
    }

    @Test
    void findsAPaymentByItsRequestId() {
        UUID requestId = UUID.randomUUID();
        Payment saved = repository.saveAndFlush(Payment.charged(requestId, UUID.randomUUID(), AMOUNT, CREATED));

        Payment read = repository.findByPaymentRequestId(requestId).orElseThrow();

        assertThat(read.getId()).isEqualTo(saved.getId());
    }

    @Test
    void findsNothingForAnUnknownRequestId() {
        assertThat(repository.findByPaymentRequestId(UUID.randomUUID())).isEmpty();
    }

    @Test
    void rejectsASecondPaymentWithTheSameRequestId() {
        UUID requestId = UUID.randomUUID();
        repository.saveAndFlush(Payment.charged(requestId, UUID.randomUUID(), AMOUNT, CREATED));
        Payment second = Payment.charged(requestId, UUID.randomUUID(), AMOUNT, CREATED);

        assertThatThrownBy(() -> repository.saveAndFlush(second))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void startsTheVersionAtZero() {
        Payment saved = repository.saveAndFlush(
            Payment.charged(UUID.randomUUID(), UUID.randomUUID(), AMOUNT, CREATED));

        assertThat(saved.getVersion()).isZero();
    }

    @Test
    void changesTheVersionWhenTheEntityIsUpdated() {
        UUID requestId = UUID.randomUUID();
        Payment saved = repository.saveAndFlush(Payment.charged(requestId, UUID.randomUUID(), AMOUNT, CREATED));
        saved.refund(LATER);

        Payment updated = repository.saveAndFlush(saved);

        Long stored = jdbc.sql("SELECT version FROM payment WHERE payment_request_id = :id")
            .param("id", requestId)
            .query(Long.class)
            .single();
        assertSoftly(softly -> {
            softly.assertThat(updated.getVersion()).isEqualTo(1L);
            softly.assertThat(stored).isEqualTo(1L);
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRows")
    void rejectsAnInvalidCombination(String description, String status, BigDecimal amount) {
        assertThatThrownBy(() -> insertPayment(status, amount))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insertPayment(String status, BigDecimal amount) {
        jdbc.sql("""
                INSERT INTO payment (id, payment_request_id, order_id, amount, status)
                VALUES (:id, :requestId, :orderId, CAST(:amount AS numeric), CAST(:status AS varchar))
                """)
            .param("id", UUID.randomUUID())
            .param("requestId", UUID.randomUUID())
            .param("orderId", UUID.randomUUID())
            .param("amount", amount)
            .param("status", status)
            .update();
    }
}
