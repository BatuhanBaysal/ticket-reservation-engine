package com.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCompleted;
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
import com.ticket.payment.service.UnsupportedMessageException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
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
class PaymentHandlerTest {

    private static final UUID REQUEST_ID = UUID.fromString("5b2d7a40-91c8-4e6f-8d3a-2c4f1a9b7e55");
    private static final UUID ORDER_ID = UUID.fromString("c3e1f6a8-2b94-4d57-9a0e-6f8d1b7c4e23");
    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");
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
    void successChargesTheRequest() {
        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        Payment payment = payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CHARGED);
            softly.assertThat(payment.getOrderId()).isEqualTo(ORDER_ID);
            softly.assertThat(payment.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void successPublishesPaymentCompleted() {
        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event -> {
            assertThat(event.topic()).isEqualTo(Topics.PAYMENT_EVENTS);
            assertThat(event.key()).isEqualTo(ORDER_ID.toString());
            assertThat(event.envelope().type()).isEqualTo(MessageTypes.PAYMENT_COMPLETED);
            assertThat(event.envelope().payload()).isEqualTo(new PaymentCompleted(REQUEST_ID, ORDER_ID, AMOUNT));
        });
    }

    @Test
    void successKeepsTheCorrelationIdOfTheCommand() {
        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().correlationId()).isEqualTo(CORRELATION_ID));
    }

    @Test
    void declineRecordsADeclinedPayment() {
        processorFor(SimulatorMode.DECLINE).process(command(AMOUNT));

        Payment payment = payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.DECLINED);
            softly.assertThat(payment.getAmount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void declinePublishesPaymentDeclinedWithCardDeclined() {
        processorFor(SimulatorMode.DECLINE).process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event -> {
            assertThat(event.envelope().type()).isEqualTo(MessageTypes.PAYMENT_DECLINED);
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentDeclined(REQUEST_ID, ORDER_ID, "CARD_DECLINED"));
        });
    }

    @Test
    void lostResponseChargesWithoutAnEvent() {
        processorFor(SimulatorMode.LOST_RESPONSE).process(command(AMOUNT));

        Payment payment = payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CHARGED);
            softly.assertThat(published()).isEmpty();
        });
    }

    @Test
    void lostResponsePublishesTheStoredResultForTheNextCommand() {
        InboxProcessor processor = processorFor(SimulatorMode.LOST_RESPONSE);
        processor.process(command(AMOUNT));

        processor.process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().payload()).isEqualTo(new PaymentCompleted(REQUEST_ID, ORDER_ID, AMOUNT)));
    }

    @Test
    void lostResponseChargesOnceForThreeCommands() {
        InboxProcessor processor = processorFor(SimulatorMode.LOST_RESPONSE);
        processor.process(command(AMOUNT));
        processor.process(command(AMOUNT));

        processor.process(command(AMOUNT));

        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(published()).hasSize(2);
        });
    }

    @Test
    void noReplyChargesWithoutAnEvent() {
        processorFor(SimulatorMode.NO_REPLY).process(command(AMOUNT));

        Payment payment = payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CHARGED);
            softly.assertThat(published()).isEmpty();
        });
    }

    @Test
    void noReplyNeverPublishesForARepeatedCommand() {
        InboxProcessor processor = processorFor(SimulatorMode.NO_REPLY);
        processor.process(command(AMOUNT));

        processor.process(command(AMOUNT));

        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(published()).isEmpty();
        });
    }

    @Test
    void theSameMessageTwiceHasOneEffect() {
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        MessageEnvelope<ProcessPaymentCommand> message = command(AMOUNT);
        processor.process(message);

        processor.process(message);

        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(published()).hasSize(1);
            softly.assertThat(rows("processed_message")).isEqualTo(1L);
        });
    }

    @Test
    void theSameKeyWithAnotherMessageIdPublishesTheStoredResult() {
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        processor.process(command(AMOUNT));

        processor.process(command(AMOUNT));

        List<Published> events = published();
        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(events).hasSize(2);
            softly.assertThat(events).allSatisfy(event ->
                assertThat(event.envelope().payload()).isEqualTo(new PaymentCompleted(REQUEST_ID, ORDER_ID, AMOUNT)));
            softly.assertThat(events.get(0).envelope().messageId()).isNotEqualTo(events.get(1).envelope().messageId());
        });
    }

    @Test
    void aRepeatedCommandIgnoresTheAmount() {
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        processor.process(command(AMOUNT));

        processor.process(command(new BigDecimal("10.0000")));

        Payment payment = payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();
        assertSoftly(softly -> {
            softly.assertThat(payment.getAmount()).isEqualByComparingTo("49.9000");
            softly.assertThat(published().get(1).envelope().payload())
                .isEqualTo(new PaymentCompleted(REQUEST_ID, ORDER_ID, AMOUNT));
        });
    }

    @Test
    void aStoredDeclinedPaymentPublishesPaymentDeclinedWithCardDeclined() {
        payments.saveAndFlush(Payment.declined(REQUEST_ID, ORDER_ID, AMOUNT, NOW));

        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().payload()).isEqualTo(new PaymentDeclined(REQUEST_ID, ORDER_ID, "CARD_DECLINED")));
    }

    @Test
    void aRefundedPaymentPublishesPaymentDeclinedWithRequestCancelled() {
        storeRefundedPayment();

        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentDeclined(REQUEST_ID, ORDER_ID, "REQUEST_CANCELLED")));
    }

    @Test
    void aCancelledPaymentPublishesPaymentDeclinedWithRequestCancelled() {
        payments.saveAndFlush(Payment.cancelled(REQUEST_ID, ORDER_ID, NOW));

        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().payload())
                .isEqualTo(new PaymentDeclined(REQUEST_ID, ORDER_ID, "REQUEST_CANCELLED")));
    }

    @Test
    void aRefundedPaymentIsNotChargedAgain() {
        storeRefundedPayment();

        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        Payment payment = payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();
        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(rows("payment")).isEqualTo(1L);
        });
    }

    @Test
    void aCancelledPaymentIsNotChargedAgain() {
        payments.saveAndFlush(Payment.cancelled(REQUEST_ID, ORDER_ID, NOW));

        processorFor(SimulatorMode.SUCCESS).process(command(AMOUNT));

        Payment payment = payments.findByPaymentRequestId(REQUEST_ID).orElseThrow();
        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            softly.assertThat(payment.getAmount()).isNull();
        });
    }

    @Test
    void theStoredResultWinsOverTheMode() {
        payments.saveAndFlush(Payment.charged(REQUEST_ID, ORDER_ID, AMOUNT, NOW));

        processorFor(SimulatorMode.DECLINE).process(command(AMOUNT));

        assertThat(published()).singleElement().satisfies(event ->
            assertThat(event.envelope().type()).isEqualTo(MessageTypes.PAYMENT_COMPLETED));
    }

    @Test
    void rollsThePaymentTheInboxRowAndTheOutboxRowBackWhenAnExceptionFollows() {
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        MessageEnvelope<ProcessPaymentCommand> message = command(AMOUNT);
        Consumer<TransactionStatus> processThenFail = status -> {
            processor.process(message);
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(processThenFail));

        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isZero();
            softly.assertThat(rows("processed_message")).isZero();
            softly.assertThat(rows("outbox_event")).isZero();
        });
    }

    @Test
    void throwsForAPayloadItDoesNotHandle() {
        MessageEnvelope<PaymentCompleted> message = new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID,
            MessageTypes.PAYMENT_COMPLETED, NOW, new PaymentCompleted(REQUEST_ID, ORDER_ID, AMOUNT));
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(UnsupportedMessageException.class)
            .hasMessageContaining("PaymentCompleted");
    }

    @Test
    void throwsForACancelPaymentCommandUntilItIsHandled() {
        MessageEnvelope<CancelPaymentCommand> message = new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID,
            MessageTypes.CANCEL_PAYMENT_COMMAND, NOW, new CancelPaymentCommand(REQUEST_ID, ORDER_ID));
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(UnsupportedMessageException.class)
            .hasMessageContaining("CancelPaymentCommand");
    }

    @Test
    void leavesNoInboxRowForAnUnsupportedPayload() {
        MessageEnvelope<PaymentCompleted> message = new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID,
            MessageTypes.PAYMENT_COMPLETED, NOW, new PaymentCompleted(REQUEST_ID, ORDER_ID, AMOUNT));
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        catchThrowable(() -> processor.process(message));

        Long rows = rows("processed_message");

        assertThat(rows).isZero();
    }

    @Test
    void rejectsAMissingEnvelope() {
        PaymentHandler handler =
            new PaymentHandler(payments, outbox, new SimulatorProperties(SimulatorMode.SUCCESS), CLOCK);

        assertThatThrownBy(() -> handler.handle(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("envelope");
    }

    private InboxProcessor processorFor(SimulatorMode mode) {
        PaymentHandler handler = new PaymentHandler(payments, outbox, new SimulatorProperties(mode), CLOCK);
        return new InboxProcessor(inbox, attempts, handler);
    }

    private void storeRefundedPayment() {
        Payment payment = Payment.charged(REQUEST_ID, ORDER_ID, AMOUNT, NOW);
        payment.refund(NOW.plusSeconds(1));
        payments.saveAndFlush(payment);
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

    private static MessageEnvelope<ProcessPaymentCommand> command(BigDecimal amount) {
        return new MessageEnvelope<>(UUID.randomUUID(), CORRELATION_ID, MessageTypes.PROCESS_PAYMENT_COMMAND, NOW,
            new ProcessPaymentCommand(REQUEST_ID, ORDER_ID, amount));
    }

    private record Published(String topic, String key, MessageEnvelope<?> envelope) {
    }
}
