package com.ticket.payment;

import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.domain.Payment;
import com.ticket.payment.domain.PaymentStatus;
import com.ticket.payment.messaging.inbox.InboxGuard;
import com.ticket.payment.messaging.outbox.OutboxWriter;
import com.ticket.payment.repository.PaymentRepository;
import com.ticket.payment.service.InboxProcessor;
import com.ticket.payment.service.PaymentCommandHandler;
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
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class PaymentConcurrencyTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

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

    @BeforeEach
    void emptyTheTables() {
        jdbc.sql("DELETE FROM outbox_event").update();
        jdbc.sql("DELETE FROM processed_message").update();
        jdbc.sql("DELETE FROM payment").update();
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoCommandsWithTheSameKeyAndDifferentMessageIdsCreateOnePayment() {
        Ids ids = Ids.fresh();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        Callable<Boolean> first = () -> processor.process(charge(ids));
        Callable<Boolean> second = () -> processor.process(charge(ids));

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(first, second));

        assertSoftly(softly -> {
            softly.assertThat(results).containsExactly(true, true);
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(rowsWithStatus("CHARGED")).isEqualTo(1L);
            softly.assertThat(payloads()).containsExactly(completed(ids), completed(ids));
            softly.assertThat(rows("processed_message")).isEqualTo(2L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void theSameMessageAtTheSameMomentHasOneEffect() {
        Ids ids = Ids.fresh();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        MessageEnvelope<ProcessPaymentCommand> message = charge(ids);
        Callable<Boolean> process = () -> processor.process(message);

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(process, process));

        assertSoftly(softly -> {
            softly.assertThat(results).containsExactlyInAnyOrder(true, false);
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(payloads()).containsExactly(completed(ids));
            softly.assertThat(rows("processed_message")).isEqualTo(1L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aChargeAndACancelAtTheSameMomentNeverLeaveACharge() {
        Ids ids = Ids.fresh();
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        Callable<Boolean> charge = () -> processor.process(charge(ids));
        Callable<Boolean> cancel = () -> processor.process(cancel(ids));

        ConcurrentRunner.runTogether(List.of(charge, cancel));

        PaymentStatus status = stored(ids).getStatus();
        List<Object> refundedEvents = List.of(completed(ids), cancelled(ids, PaymentCancelled.REFUNDED));
        List<Object> cancelledEvents = List.of(cancelled(ids, PaymentCancelled.CANCELLED), requestCancelled(ids));
        assertSoftly(softly -> {
            softly.assertThat(status).isIn(PaymentStatus.REFUNDED, PaymentStatus.CANCELLED);
            softly.assertThat(rowsWithStatus("CHARGED")).isZero();
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(payloads()).containsExactlyInAnyOrderElementsOf(
                status == PaymentStatus.REFUNDED ? refundedEvents : cancelledEvents);
            softly.assertThat(rows("processed_message")).isEqualTo(2L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoCancelsAtTheSameMomentRefundOnce() {
        Ids ids = Ids.fresh();
        payments.saveAndFlush(Payment.charged(ids.request(), ids.order(), AMOUNT, NOW));
        InboxProcessor processor = processorFor(SimulatorMode.SUCCESS);
        Callable<Boolean> first = () -> processor.process(cancel(ids));
        Callable<Boolean> second = () -> processor.process(cancel(ids));

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(first, second));

        Payment payment = stored(ids);
        assertSoftly(softly -> {
            softly.assertThat(results).containsExactly(true, true);
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            softly.assertThat(payment.getVersion()).isEqualTo(1L);
            softly.assertThat(rowsWithStatus("CHARGED")).isZero();
            softly.assertThat(payloads()).containsExactly(
                cancelled(ids, PaymentCancelled.REFUNDED), cancelled(ids, PaymentCancelled.REFUNDED));
            softly.assertThat(rows("processed_message")).isEqualTo(2L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void threeCommandsOfOneKeyAtTheSameMomentWithLostResponseChargeOnce() {
        Ids ids = Ids.fresh();
        InboxProcessor processor = processorFor(SimulatorMode.LOST_RESPONSE);
        Callable<Boolean> first = () -> processor.process(charge(ids));
        Callable<Boolean> second = () -> processor.process(charge(ids));
        Callable<Boolean> third = () -> processor.process(charge(ids));

        ConcurrentRunner.runTogether(List.of(first, second, third));

        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(rowsWithStatus("CHARGED")).isEqualTo(1L);
            softly.assertThat(payloads()).containsExactly(completed(ids), completed(ids));
            softly.assertThat(rows("processed_message")).isEqualTo(3L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void anExceptionAfterTheChargeLeavesNothing() {
        Ids ids = Ids.fresh();
        InboxProcessor processor = processorThatFailsOnce(SimulatorMode.SUCCESS);
        MessageEnvelope<ProcessPaymentCommand> message = charge(ids);

        catchThrowable(() -> processor.process(message));

        assertSoftly(softly -> {
            softly.assertThat(rows("payment")).isZero();
            softly.assertThat(rows("processed_message")).isZero();
            softly.assertThat(rows("outbox_event")).isZero();
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void anExceptionAfterTheRefundLeavesTheChargedPayment() {
        Ids ids = Ids.fresh();
        payments.saveAndFlush(Payment.charged(ids.request(), ids.order(), AMOUNT, NOW));
        InboxProcessor processor = processorThatFailsOnce(SimulatorMode.SUCCESS);
        MessageEnvelope<CancelPaymentCommand> message = cancel(ids);

        catchThrowable(() -> processor.process(message));

        Payment payment = stored(ids);
        assertSoftly(softly -> {
            softly.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CHARGED);
            softly.assertThat(payment.getVersion()).isZero();
            softly.assertThat(rows("processed_message")).isZero();
            softly.assertThat(rows("outbox_event")).isZero();
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aFailingCommandDoesNotBlockTheSameKeyAtTheSameMoment() {
        Ids ids = Ids.fresh();
        InboxProcessor processor = processorThatFailsOnce(SimulatorMode.SUCCESS);
        Callable<Attempt> first = () -> attempt(processor, charge(ids));
        Callable<Attempt> second = () -> attempt(processor, charge(ids));

        List<Attempt> results = ConcurrentRunner.runTogether(List.of(first, second));

        List<Attempt> failed = results.stream().filter(attempt -> !attempt.succeeded()).toList();
        assertSoftly(softly -> {
            softly.assertThat(failed).hasSize(1);
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(rowsWithStatus("CHARGED")).isEqualTo(1L);
            softly.assertThat(payloads()).containsExactly(completed(ids));
            softly.assertThat(rows("processed_message")).isEqualTo(1L);
            softly.assertThat(inboxHas(failed.get(0).message().messageId())).isFalse();
        });

        boolean handled = processor.process(failed.get(0).message());

        assertSoftly(softly -> {
            softly.assertThat(handled).isTrue();
            softly.assertThat(rows("payment")).isEqualTo(1L);
            softly.assertThat(payloads()).containsExactly(completed(ids), completed(ids));
        });
    }

    private InboxProcessor processorFor(SimulatorMode mode) {
        return new InboxProcessor(inbox, attempts, handlerFor(mode));
    }

    private InboxProcessor processorThatFailsOnce(SimulatorMode mode) {
        return new InboxProcessor(inbox, attempts, new FailOnce(handlerFor(mode)));
    }

    private PaymentHandler handlerFor(SimulatorMode mode) {
        return new PaymentHandler(payments, outbox, new SimulatorProperties(mode), CLOCK);
    }

    private static Attempt attempt(InboxProcessor processor, MessageEnvelope<ProcessPaymentCommand> message) {
        try {
            processor.process(message);
            return new Attempt(message, true);
        } catch (IllegalStateException e) {
            return new Attempt(message, false);
        }
    }

    private Payment stored(Ids ids) {
        return payments.findByPaymentRequestId(ids.request()).orElseThrow();
    }

    private List<Object> payloads() {
        return jdbc.sql("SELECT CAST(payload AS text) FROM outbox_event ORDER BY created_at")
            .query(String.class)
            .list()
            .stream()
            .<Object>map(json -> codec.fromJson(json).payload())
            .toList();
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

    private boolean inboxHas(UUID messageId) {
        Long rows = jdbc.sql("SELECT count(*) FROM processed_message WHERE message_id = :id")
            .param("id", messageId)
            .query(Long.class)
            .single();
        return rows == 1L;
    }

    private static MessageEnvelope<ProcessPaymentCommand> charge(Ids ids) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-concurrency", MessageTypes.PROCESS_PAYMENT_COMMAND, NOW,
            new ProcessPaymentCommand(ids.request(), ids.order(), AMOUNT));
    }

    private static MessageEnvelope<CancelPaymentCommand> cancel(Ids ids) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-concurrency", MessageTypes.CANCEL_PAYMENT_COMMAND, NOW,
            new CancelPaymentCommand(ids.request(), ids.order()));
    }

    private static PaymentCompleted completed(Ids ids) {
        return new PaymentCompleted(ids.request(), ids.order(), AMOUNT);
    }

    private static PaymentCancelled cancelled(Ids ids, String outcome) {
        return new PaymentCancelled(ids.request(), ids.order(), outcome);
    }

    private static PaymentDeclined requestCancelled(Ids ids) {
        return new PaymentDeclined(ids.request(), ids.order(), "REQUEST_CANCELLED");
    }

    private record Ids(UUID request, UUID order) {

        static Ids fresh() {
            return new Ids(UUID.randomUUID(), UUID.randomUUID());
        }
    }

    private record Attempt(MessageEnvelope<ProcessPaymentCommand> message, boolean succeeded) {
    }

    private static final class FailOnce implements PaymentCommandHandler {

        private final PaymentCommandHandler delegate;
        private final AtomicBoolean armed = new AtomicBoolean(true);

        FailOnce(PaymentCommandHandler delegate) {
            this.delegate = delegate;
        }

        @Override
        public void handle(MessageEnvelope<?> envelope) {
            delegate.handle(envelope);
            if (armed.compareAndSet(true, false)) {
                throw new IllegalStateException("boom");
            }
        }
    }
}
