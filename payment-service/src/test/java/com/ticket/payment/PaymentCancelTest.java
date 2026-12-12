package com.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.domain.Payment;
import com.ticket.payment.domain.PaymentStatus;
import com.ticket.payment.messaging.inbox.InboxGuard;
import com.ticket.payment.messaging.outbox.OutboxWriter;
import com.ticket.payment.repository.PaymentRepository;
import com.ticket.payment.service.InboxProcessor;
import com.ticket.payment.service.PaymentHandler;
import com.ticket.payment.service.SimulatorMode;
import com.ticket.payment.service.SimulatorProperties;
import com.ticket.payment.service.TransactionAttempts;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
class PaymentCancelTest {

    private static final UUID REQUEST_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");
    private static final UUID ORDER_ID = UUID.fromString("c3e1f6a8-2b94-4d57-9a0e-6f8d1b7c4e23");
    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String CORRELATION_ID = "c-7f3a91";

    @Autowired
    private InboxGuard inbox;

    @Autowired
    private TransactionAttempts attempts;

    @Autowired
    private PaymentRepository payments;

    @Autowired
    private OutboxWriter outbox;

    @Autowired
    private MessageCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void emptyTheTables() {
        jdbc.sql("DELETE FROM outbox_event").update();
        jdbc.sql("DELETE FROM processed_message").update();
        jdbc.sql("DELETE FROM payment").update();
    }

    @Test
    void cancelRefundsAChargedPayment() {
        storeCharged();

        processorFor(SimulatorMode.SUCCESS).process(cancel());

        assertThat(stored().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void cancelOfAChargedPaymentPublishesRefunded() {
        storeCharged();

        processorFor(SimulatorMode.SUCCESS).process(cancel());

        assertThat(published()).singleElement().satisfies(event -> {
            assertThat(event.topic()).isEqualTo(Topics.PAYMENT_EVENTS);
            assertThat(event.key()).isEqualTo(ORDER_ID.toString());
            assertThat(event.envelope().type()).isEqualTo(MessageTypes.PAYMENT_CANCELLED);
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.REFUNDED));
        });
    }

    @Test
    void cancelKeepsTheAmountOfARefundedPayment() {
        storeCharged();

        processorFor(SimulatorMode.SUCCESS).process(cancel());

        assertThat(stored().getAmount()).isEqualByComparingTo("49.9000");
    }

    @Test
    void cancelKeepsTheCorrelationIdOfTheCommand() {
        storeCharged();

        processorFor(SimulatorMode.SUCCESS).process(cancel());

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().correlationId()).isEqualTo(CORRELATION_ID));
    }

    @Test
    void cancelWithoutAPaymentRecordsCancelled() {
        processorFor(SimulatorMode.SUCCESS).process(cancel());

        Payment payment = stored();

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            softly.assertThat(payment.getAmount()).isNull();
            softly.assertThat(payment.getOrderId()).isEqualTo(ORDER_ID);
        });
    }

    @Test
    void cancelWithoutAPaymentPublishesCancelled() {
        processorFor(SimulatorMode.SUCCESS).process(cancel());

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.CANCELLED)));
    }

    @Test
    void aChargeAfterACancelWithoutAPaymentChargesNothing() {
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        processor.process(cancel());

        processor.process(charge());

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(published().get(1).envelope().payload())
                .isEqualTo(new PaymentDeclined(REQUEST_ID, ORDER_ID, "REQUEST_CANCELLED"));
        });
    }

    @Test
    void aChargeAfterARefundChargesNothing() {
        storeCharged();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        processor.process(cancel());

        processor.process(charge());

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(published().get(1).envelope().payload())
                .isEqualTo(new PaymentDeclined(REQUEST_ID, ORDER_ID, "REQUEST_CANCELLED"));
        });
    }

    @Test
    void aRepeatedCancelChangesNothing() {
        storeCharged();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        processor.process(cancel());

        processor.process(cancel());

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(stored().getVersion()).isEqualTo(1L);
            softly.assertThat(rows("payment")).isEqualTo(1L);
        });
    }

    @Test
    void aRepeatedCancelRepeatsTheRefundedOutcome() {
        storeCharged();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        processor.process(cancel());

        processor.process(cancel());

        assertThat(published()).hasSize(2).allSatisfy(event ->
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.REFUNDED)));
    }

    @Test
    void aRepeatedCancelOfACancelledPaymentRepeatsCancelled() {
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        processor.process(cancel());

        processor.process(cancel());

        assertThat(published()).hasSize(2).allSatisfy(event ->
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.CANCELLED)));
    }

    @Test
    void cancelOfADeclinedPaymentChangesNothing() {
        payments.saveAndFlush(Payment.declined(REQUEST_ID, ORDER_ID, AMOUNT, NOW));

        processorFor(SimulatorMode.SUCCESS).process(cancel());

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.DECLINED);
            softly.assertThat(stored().getVersion()).isZero();
        });
    }

    @Test
    void cancelOfADeclinedPaymentPublishesCancelled() {
        payments.saveAndFlush(Payment.declined(REQUEST_ID, ORDER_ID, AMOUNT, NOW));

        processorFor(SimulatorMode.SUCCESS).process(cancel());

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.CANCELLED)));
    }

    @ParameterizedTest
    @EnumSource(SimulatorMode.class)
    void cancelAnswersInEveryMode(SimulatorMode mode) {
        storeCharged();

        processorFor(mode).process(cancel());

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(published()).singleElement().satisfies(event ->
                assertThat(event.envelope().payload())
                    .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.REFUNDED)));
        });
    }

    @Test
    void theSameCancelMessageTwiceHasOneEffect() {
        storeCharged();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        MessageEnvelope<CancelPaymentCommand> message = cancel();
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(published()).hasSize(1);
            softly.assertThat(rows("processed_message")).isEqualTo(1L);
            softly.assertThat(stored().getVersion()).isEqualTo(1L);
        });
    }

    @Test
    void rollsTheRefundTheInboxRowAndTheOutboxRowBackWhenAnExceptionFollows() {
        storeCharged();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        MessageEnvelope<CancelPaymentCommand> message = cancel();
        Consumer<TransactionStatus> cancelThenFail = status -> {
            processor.process(message);
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(cancelThenFail));

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.CHARGED);
            softly.assertThat(stored().getVersion()).isZero();
            softly.assertThat(rows("processed_message")).isZero();
            softly.assertThat(rows("outbox_event")).isZero();
        });
    }

    @Test
    void rollsTheCancelledRecordBackWhenAnExceptionFollows() {
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        MessageEnvelope<CancelPaymentCommand> message = cancel();
        Consumer<TransactionStatus> cancelThenFail = status -> {
            processor.process(message);
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(cancelThenFail));

        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isZero();
            softly.assertThat(rows("processed_message")).isZero();
            softly.assertThat(rows("outbox_event")).isZero();
        });
    }

    @Test
    void aLostResponseChargeIsRefundedByACancel() {
        processorFor(SimulatorMode.LOST_RESPONSE).process(charge());

        processorFor(SimulatorMode.LOST_RESPONSE).process(cancel());

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(rowsWithStatus("CHARGED")).isZero();
            softly.assertThat(published()).singleElement().satisfies(event ->
                assertThat(event.envelope().payload())
                    .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.REFUNDED)));
        });
    }

    @Test
    void aNoReplyChargeIsRefundedByACancel() {
        processorFor(SimulatorMode.NO_REPLY).process(charge());

        processorFor(SimulatorMode.NO_REPLY).process(cancel());

        assertSoftly(softly -> {
            softly.assertThat(stored().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(rowsWithStatus("CHARGED")).isZero();
            softly.assertThat(published()).singleElement().satisfies(event ->
                assertThat(event.envelope().payload())
                    .isEqualTo(new PaymentCancelled(REQUEST_ID, ORDER_ID, PaymentCancelled.REFUNDED)));
        });
    }

    private InboxProcessor processorFor(SimulatorMode mode) {
        PaymentHandler handler = new PaymentHandler(payments, outbox, new SimulatorProperties(mode), CLOCK);
        return new InboxProcessor(inbox, attempts, handler);
    }

    private void storeCharged() {
        payments.saveAndFlush(Payment.charged(REQUEST_ID, ORDER_ID, AMOUNT, NOW));
    }

    private Payment stored() {
        return payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();
    }

    private List<Published> published() {
        return jdbc.sql("""
                SELECT topic, message_key, CAST(payload AS text) AS payload
                FROM outbox_event ORDER BY created_at
                """)
            .query((resultSet, rowNumber) -> new Published(
                resultSet.getString("topic"),
                resultSet.getString("message_key"),
                codec.fromJson(resultSet.getString("payload"))))
            .list();
    }

    private Long rows(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private Long rowsWithStatus(String status) {
        return jdbc.sql("SELECT count(*) FROM payment WHERE status = :status")
            .param("status", status)
            .query(Long.class)
            .single();
    }

    private static MessageEnvelope<CancelPaymentCommand> cancel() {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, MessageTypes.CANCEL_PAYMENT_COMMAND, NOW,
            new CancelPaymentCommand(REQUEST_ID, ORDER_ID));
    }

    private static MessageEnvelope<ProcessPaymentCommand> charge() {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, MessageTypes.PROCESS_PAYMENT_COMMAND, NOW,
            new ProcessPaymentCommand(REQUEST_ID, ORDER_ID, AMOUNT));
    }

    private record Published(String topic, String key, MessageEnvelope<?> envelope) {
    }
}
