package com.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.payment.CancelPaymentCommand;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.payment.messaging.kafka.DeadLetterTopics;
import com.ticket.payment.service.PaymentCommandHandler;
import com.ticket.payment.service.UnsupportedMessageException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.kafka.KafkaContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "spring.kafka.admin.auto-create=true",
        "payment.consumer.enabled=true",
        "payment.consumer.retry-interval=100ms"})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class PaymentCommandListenerKafkaTest {

    private static final String GROUP = "payment-service";
    private static final String COMMANDS_DLT = DeadLetterTopics.of(Topics.PAYMENT_COMMANDS);
    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Duration LONG_WAIT = Duration.ofSeconds(30);

    @MockitoBean
    private PaymentCommandHandler handler;

    @MockitoSpyBean
    private MessageCodec codec;

    @Autowired
    private KafkaTemplate<String, String> template;

    @Autowired
    private KafkaContainer kafka;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private Environment environment;

    @BeforeEach
    void emptyTheInbox() {
        jdbc.sql("DELETE FROM processed_message").update();
    }

    @Test
    void passesAProcessPaymentCommandToTheHandler() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<ProcessPaymentCommand> command = processPayment(orderId, "c-1");
        send(orderId.toString(), codec.toJson(command));

        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(command.messageId())));
    }

    @Test
    void passesACancelPaymentCommandToTheHandler() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<CancelPaymentCommand> command = cancelPayment(orderId, "c-1");
        send(orderId.toString(), codec.toJson(command));

        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(command.messageId())));
    }

    @Test
    void handlesTheSameMessageTwiceOnce() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<ProcessPaymentCommand> repeated = processPayment(orderId, "c-1");
        MessageEnvelope<CancelPaymentCommand> sentinel = cancelPayment(orderId, "c-2");
        send(orderId.toString(), codec.toJson(repeated));
        send(orderId.toString(), codec.toJson(repeated));
        send(orderId.toString(), codec.toJson(sentinel));
        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(sentinel.messageId())));

        Long inboxRows = jdbc.sql("SELECT count(*) FROM processed_message WHERE message_id IN (:first, :second)")
            .param("first", repeated.messageId())
            .param("second", sentinel.messageId())
            .query(Long.class)
            .single();

        assertSoftly(softly -> {
            softly.assertThat(inboxRows).isEqualTo(2L);
            verify(handler, times(1)).handle(withMessageId(repeated.messageId()));
        });
    }

    @Test
    void sendsAnInvalidMessageToTheDeadLetterTopic() {
        UUID orderId = UUID.randomUUID();
        send(orderId.toString(), "this is not json");

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(COMMANDS_DLT, orderId, 1);

        assertThat(deadLetters).singleElement().satisfies(record ->
            assertThat(record.value()).isEqualTo("this is not json"));
    }

    @Test
    void doesNotRetryAnInvalidMessage() {
        UUID orderId = UUID.randomUUID();
        String value = "this is not json either " + orderId;
        send(orderId.toString(), value);
        recordsOf(COMMANDS_DLT, orderId, 1);

        verify(codec, times(1)).fromJson(value);
    }

    @Test
    void keepsTheKeyAndThePartitionOfADeadLetter() {
        UUID orderId = UUID.randomUUID();
        RecordMetadata sent = send(orderId.toString(), "this is not json");

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(COMMANDS_DLT, orderId, 1);

        assertSoftly(softly -> {
            softly.assertThat(deadLetters.get(0).key()).isEqualTo(orderId.toString());
            softly.assertThat(deadLetters.get(0).partition()).isEqualTo(sent.partition());
        });
    }

    @Test
    void sendsAnUnknownTypeToTheDeadLetterTopicWithoutRetries() {
        UUID orderId = UUID.randomUUID();
        String value = unknownTypeMessage(orderId);
        send(orderId.toString(), value);

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(COMMANDS_DLT, orderId, 1);

        assertThat(deadLetters).hasSize(1);
        verify(codec, times(1)).fromJson(value);
    }

    @Test
    void sendsAnUnsupportedMessageToTheDeadLetterTopicWithoutRetries() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<PaymentCompleted> event = new MessageEnvelope<>(UUID.randomUUID(), "c-1",
            MessageTypes.PAYMENT_COMPLETED, Instant.parse("2026-12-10T10:15:30.123Z"),
            new PaymentCompleted(orderId, orderId, AMOUNT));
        doThrow(new UnsupportedMessageException(event.type())).when(handler).handle(withMessageId(event.messageId()));
        send(orderId.toString(), codec.toJson(event));

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(COMMANDS_DLT, orderId, 1);

        assertThat(deadLetters).hasSize(1);
        verify(handler, times(1)).handle(withMessageId(event.messageId()));
    }

    @Test
    void sendsARecordWithoutAValueToTheDeadLetterTopic() {
        UUID orderId = UUID.randomUUID();
        send(orderId.toString(), null);

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(COMMANDS_DLT, orderId, 1);

        assertThat(deadLetters).singleElement().satisfies(record -> assertThat(record.value()).isNull());
    }

    @Test
    void retriesAFailingHandlerThreeTimesThenSendsTheRecordToTheDeadLetterTopic() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<ProcessPaymentCommand> command = processPayment(orderId, "c-1");
        doThrow(new IllegalStateException("boom")).when(handler).handle(withMessageId(command.messageId()));
        send(orderId.toString(), codec.toJson(command));
        recordsOf(COMMANDS_DLT, orderId, 1);

        verify(handler, times(4)).handle(withMessageId(command.messageId()));
    }

    @Test
    void rollsTheInboxRowBackWhenTheHandlerFails() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<ProcessPaymentCommand> command = processPayment(orderId, "c-1");
        doThrow(new IllegalStateException("boom")).when(handler).handle(withMessageId(command.messageId()));
        send(orderId.toString(), codec.toJson(command));
        recordsOf(COMMANDS_DLT, orderId, 1);

        Long inboxRows = jdbc.sql("SELECT count(*) FROM processed_message WHERE message_id = :id")
            .param("id", command.messageId())
            .query(Long.class)
            .single();

        assertThat(inboxRows).isZero();
    }

    @Test
    void doesNotLetAFailingMessageBlockTheNextOne() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<ProcessPaymentCommand> next = processPayment(orderId, "c-1");
        send(orderId.toString(), "this is not json");
        send(orderId.toString(), codec.toJson(next));

        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(next.messageId())));
    }

    @Test
    void commitsTheOffsetAfterTheHandler() {
        UUID orderId = UUID.randomUUID();
        RecordMetadata sent = send(orderId.toString(), codec.toJson(processPayment(orderId, "c-1")));

        await().atMost(LONG_WAIT).untilAsserted(() ->
            assertThat(committedOffsetOf(sent)).isGreaterThan(sent.offset()));
    }

    @Test
    void commitsTheOffsetOfADeadLetter() {
        UUID orderId = UUID.randomUUID();
        RecordMetadata sent = send(orderId.toString(), "this is not json");
        recordsOf(COMMANDS_DLT, orderId, 1);

        await().atMost(LONG_WAIT).untilAsserted(() ->
            assertThat(committedOffsetOf(sent)).isGreaterThan(sent.offset()));
    }

    @Test
    void logLinesOfAMessageCarryItsCorrelationId() {
        UUID orderId = UUID.randomUUID();
        try (LogCapture logs = LogCapture.of("com.ticket.payment")) {
            send(orderId.toString(), codec.toJson(processPayment(orderId, "c-log-1")));

            await().atMost(LONG_WAIT).untilAsserted(() ->
                assertThat(logs.mdcValues("correlationId")).contains("c-log-1"));
        }
    }

    @Test
    void printsTheCorrelationIdInTheLogPattern() {
        String pattern = environment.getProperty("logging.pattern.level");

        assertThat(pattern).contains("%X{correlationId");
    }

    private RecordMetadata send(String key, String value) {
        try {
            return template.send(Topics.PAYMENT_COMMANDS, key, value)
                .get(30, TimeUnit.SECONDS)
                .getRecordMetadata();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("The message was not sent", e);
        }
    }

    private List<ConsumerRecord<String, String>> recordsOf(String topic, UUID orderId, int count) {
        String key = orderId.toString();
        return TopicReader
            .readUntil(kafka.getBootstrapServers(), topic,
                records -> withKey(records, key).size() >= count, LONG_WAIT)
            .stream()
            .filter(record -> key.equals(record.key()))
            .toList();
    }

    private static List<ConsumerRecord<String, String>> withKey(List<ConsumerRecord<String, String>> records, String key) {
        return records.stream().filter(record -> key.equals(record.key())).toList();
    }

    private long committedOffsetOf(RecordMetadata sent) {
        return GroupOffsets.committed(kafka.getBootstrapServers(), GROUP, sent.topic(), sent.partition());
    }

    private static MessageEnvelope<?> withMessageId(UUID messageId) {
        return argThat(envelope -> messageId.equals(envelope.messageId()));
    }

    private static MessageEnvelope<ProcessPaymentCommand> processPayment(UUID orderId, String correlationId) {
        return new MessageEnvelope<>(UUID.randomUUID(), correlationId, MessageTypes.PROCESS_PAYMENT_COMMAND,
            Instant.parse("2026-12-10T10:15:30.123Z"), new ProcessPaymentCommand(orderId, orderId, AMOUNT));
    }

    private static MessageEnvelope<CancelPaymentCommand> cancelPayment(UUID orderId, String correlationId) {
        return new MessageEnvelope<>(UUID.randomUUID(), correlationId, MessageTypes.CANCEL_PAYMENT_COMMAND,
            Instant.parse("2026-12-10T10:15:30.123Z"), new CancelPaymentCommand(orderId, orderId));
    }

    private static String unknownTypeMessage(UUID orderId) {
        return "{\"messageId\":\"" + UUID.randomUUID() + "\",\"correlationId\":\"c-1\","
            + "\"type\":\"NoSuchMessage\",\"occurredAt\":\"2026-12-10T10:15:30.123Z\","
            + "\"payload\":{\"orderId\":\"" + orderId + "\"}}";
    }
}
