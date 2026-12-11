package com.ticket.payment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.messaging.outbox.OutboxWriter;
import com.ticket.payment.service.InboxProcessor;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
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
class PaymentHandlerOutboxFailureTest {

    @MockitoBean
    private OutboxWriter outbox;

    @Autowired
    private InboxProcessor processor;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void emptyTheTablesAndBreakTheWriter() {
        jdbc.sql("DELETE FROM processed_message").update();
        jdbc.sql("DELETE FROM payment").update();
        doThrow(new IllegalStateException("boom")).when(outbox).write(any(), any(), any());
    }

    @Test
    void throwsTheFailureOfTheOutboxWrite() {
        MessageEnvelope<ProcessPaymentCommand> message = command();

        assertThatThrownBy(() -> processor.process(message))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");
    }

    @Test
    void rollsThePaymentAndTheInboxRowBackWhenTheOutboxWriteFails() {
        MessageEnvelope<ProcessPaymentCommand> message = command();
        catchThrowable(() -> processor.process(message));

        Long payments = jdbc.sql("SELECT count(*) FROM payment").query(Long.class).single();
        Long inboxRows = jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();

        assertSoftly(softly -> {
            softly.assertThat(payments).isZero();
            softly.assertThat(inboxRows).isZero();
        });
    }

    private static MessageEnvelope<ProcessPaymentCommand> command() {
        UUID requestId = UUID.randomUUID();
        return new MessageEnvelope<>(UUID.randomUUID(), "c-test", MessageTypes.PROCESS_PAYMENT_COMMAND,
            Instant.parse("2026-12-11T10:00:00Z"),
            new ProcessPaymentCommand(requestId, requestId, new BigDecimal("49.9000")));
    }
}
