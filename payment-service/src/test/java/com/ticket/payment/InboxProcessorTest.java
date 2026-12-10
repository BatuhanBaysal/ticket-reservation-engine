package com.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.domain.Payment;
import com.ticket.payment.repository.PaymentRepository;
import com.ticket.payment.service.InboxProcessor;
import com.ticket.payment.service.PaymentCommandHandler;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class InboxProcessorTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant NOW = Instant.parse("2026-12-10T10:15:30Z");

    @MockitoBean
    private PaymentCommandHandler handler;

    @Autowired
    private InboxProcessor processor;

    @Autowired
    private PaymentRepository payments;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void emptyTheTables() {
        jdbc.sql("DELETE FROM processed_message").update();
        jdbc.sql("DELETE FROM payment").update();
    }

    @Test
    void runsTheHandlerForANewMessage() {
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());

        processor.process(message);

        verify(handler).handle(message);
    }

    @Test
    void returnsTrueForANewMessage() {
        boolean handled = processor.process(processPayment(UUID.randomUUID()));

        assertThat(handled).isTrue();
    }

    @Test
    void returnsFalseForARepeat() {
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());
        processor.process(message);

        boolean handled = processor.process(message);

        assertThat(handled).isFalse();
    }

    @Test
    void runsTheHandlerOnceForTheSameMessageTwice() {
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());
        processor.process(message);

        processor.process(message);

        verify(handler, times(1)).handle(message);
    }

    @Test
    void storesOneInboxRowForARepeatedMessage() {
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());
        processor.process(message);

        processor.process(message);

        assertThat(inboxRows()).isEqualTo(1L);
    }

    @Test
    void runsTheHandlerForTwoMessagesWithTheSameContent() {
        UUID requestId = UUID.randomUUID();
        processor.process(processPayment(requestId));

        processor.process(processPayment(requestId));

        verify(handler, times(2)).handle(any());
    }

    @Test
    void takesTheInboxRowBackWhenTheHandlerFails() {
        doThrow(new IllegalStateException("boom")).when(handler).handle(any());
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());
        catchThrowable(() -> processor.process(message));

        Long rows = inboxRows();

        assertThat(rows).isZero();
    }

    @Test
    void passesTheFailureOfTheHandlerOn() {
        doThrow(new IllegalStateException("boom")).when(handler).handle(any());
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");
    }

    @Test
    void runsTheHandlerWhenAFailedMessageIsDeliveredAgain() {
        doThrow(new IllegalStateException("boom")).doNothing().when(handler).handle(any());
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());
        catchThrowable(() -> processor.process(message));

        boolean handled = processor.process(message);

        assertThat(handled).isTrue();
    }

    @Test
    void rejectsAMissingEnvelope() {
        assertThatThrownBy(() -> processor.process(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("envelope");
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void handlingTheSameMessageAtTheSameMomentRunsTheHandlerOnce() {
        doNothing().when(handler).handle(any());
        MessageEnvelope<ProcessPaymentCommand> message = processPayment(UUID.randomUUID());
        Callable<Boolean> process = () -> processor.process(message);

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(process, process));

        assertThat(results).containsExactlyInAnyOrder(true, false);
        verify(handler, times(1)).handle(message);
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoMessagesForOnePaymentAtTheSameMomentCreateOnePayment() {
        UUID requestId = UUID.randomUUID();
        doAnswer(invocation -> {
            if (payments.findByPaymentRequestId(requestId).isEmpty()) {
                payments.saveAndFlush(Payment.charged(requestId, requestId, AMOUNT, NOW));
            }
            return null;
        }).when(handler).handle(any());
        MessageEnvelope<ProcessPaymentCommand> first = processPayment(requestId);
        MessageEnvelope<ProcessPaymentCommand> second = processPayment(requestId);
        Callable<Boolean> processFirst = () -> processor.process(first);
        Callable<Boolean> processSecond = () -> processor.process(second);

        List<Boolean> results = ConcurrentRunner.runTogether(List.of(processFirst, processSecond));

        assertSoftly(softly -> {
            softly.assertThat(results).containsExactly(true, true);
            softly.assertThat(paymentRows(requestId)).isEqualTo(1L);
            softly.assertThat(inboxRows()).isEqualTo(2L);
        });
    }

    private Long inboxRows() {
        return jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();
    }

    private Long paymentRows(UUID requestId) {
        return jdbc.sql("SELECT count(*) FROM payment WHERE payment_request_id = :id")
            .param("id", requestId)
            .query(Long.class)
            .single();
    }

    private static MessageEnvelope<ProcessPaymentCommand> processPayment(UUID requestId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-1", MessageTypes.PROCESS_PAYMENT_COMMAND,
            Instant.parse("2026-12-10T10:15:30.123Z"), new ProcessPaymentCommand(requestId, requestId, AMOUNT));
    }
}
