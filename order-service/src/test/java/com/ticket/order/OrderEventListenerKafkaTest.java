package com.ticket.order;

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
import com.ticket.events.inventory.SeatHeld;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.order.messaging.kafka.DeadLetterTopics;
import com.ticket.order.service.OrderEventHandler;
import com.ticket.order.service.UnknownOrderException;
import com.ticket.order.service.UnsupportedMessageException;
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
        "order.consumer.enabled=true",
        "order.consumer.retry-interval=100ms"})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OrderEventListenerKafkaTest {

    private static final String GROUP = "order-service";
    private static final String INVENTORY_DLT = DeadLetterTopics.of(Topics.INVENTORY_EVENTS);
    private static final String PAYMENT_DLT = DeadLetterTopics.of(Topics.PAYMENT_EVENTS);
    private static final Duration LONG_WAIT = Duration.ofSeconds(30);

    @MockitoBean
    private OrderEventHandler handler;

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
    void passesAnInventoryEventToTheHandler() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> event = seatHeld(orderId, "c-1");
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(event));

        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(event.messageId())));
    }

    @Test
    void passesAPaymentEventToTheHandler() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<PaymentCompleted> event = paymentCompleted(orderId, "c-1");
        send(Topics.PAYMENT_EVENTS, orderId.toString(), codec.toJson(event));

        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(event.messageId())));
    }

    @Test
    void handlesTheSameMessageTwiceOnce() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> repeated = seatHeld(orderId, "c-1");
        MessageEnvelope<SeatHeld> sentinel = seatHeld(orderId, "c-2");
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(repeated));
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(repeated));
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(sentinel));
        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(sentinel.messageId())));

        Long inboxRows = jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();

        assertSoftly(softly -> {
            softly.assertThat(inboxRows).isEqualTo(2L);
            verify(handler, times(1)).handle(withMessageId(repeated.messageId()));
        });
    }

    @Test
    void sendsAnInvalidInventoryEventToTheDeadLetterTopic() {
        UUID orderId = UUID.randomUUID();
        send(Topics.INVENTORY_EVENTS, orderId.toString(), "this is not json");

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(INVENTORY_DLT, orderId, 1);

        assertThat(deadLetters).singleElement().satisfies(record ->
            assertThat(record.value()).isEqualTo("this is not json"));
    }

    @Test
    void sendsAnInvalidPaymentEventToTheDeadLetterTopic() {
        UUID orderId = UUID.randomUUID();
        send(Topics.PAYMENT_EVENTS, orderId.toString(), "this is not json");

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(PAYMENT_DLT, orderId, 1);

        assertThat(deadLetters).singleElement().satisfies(record ->
            assertThat(record.value()).isEqualTo("this is not json"));
    }

    @Test
    void doesNotRetryAnInvalidMessage() {
        UUID orderId = UUID.randomUUID();
        String value = "this is not json either " + orderId;
        send(Topics.INVENTORY_EVENTS, orderId.toString(), value);
        recordsOf(INVENTORY_DLT, orderId, 1);

        verify(codec, times(1)).fromJson(value);
    }

    @Test
    void keepsTheKeyAndThePartitionOfADeadLetter() {
        UUID orderId = UUID.randomUUID();
        RecordMetadata sent = send(Topics.INVENTORY_EVENTS, orderId.toString(), "this is not json");

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(INVENTORY_DLT, orderId, 1);

        assertSoftly(softly -> {
            softly.assertThat(deadLetters.get(0).key()).isEqualTo(orderId.toString());
            softly.assertThat(deadLetters.get(0).partition()).isEqualTo(sent.partition());
        });
    }

    @Test
    void sendsAnUnknownTypeToTheDeadLetterTopicWithoutRetries() {
        UUID orderId = UUID.randomUUID();
        String value = unknownTypeMessage(orderId);
        send(Topics.INVENTORY_EVENTS, orderId.toString(), value);

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(INVENTORY_DLT, orderId, 1);

        assertThat(deadLetters).hasSize(1);
        verify(codec, times(1)).fromJson(value);
    }

    @Test
    void sendsAnUnknownOrderToTheDeadLetterTopicWithoutRetries() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> event = seatHeld(orderId, "c-1");
        doThrow(new UnknownOrderException(orderId)).when(handler).handle(withMessageId(event.messageId()));
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(event));

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(INVENTORY_DLT, orderId, 1);

        assertThat(deadLetters).hasSize(1);
        verify(handler, times(1)).handle(withMessageId(event.messageId()));
    }

    @Test
    void sendsAnUnsupportedMessageToTheDeadLetterTopicWithoutRetries() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<PaymentCompleted> event = paymentCompleted(orderId, "c-1");
        doThrow(new UnsupportedMessageException(event.type())).when(handler)
            .handle(withMessageId(event.messageId()));
        send(Topics.PAYMENT_EVENTS, orderId.toString(), codec.toJson(event));

        List<ConsumerRecord<String, String>> deadLetters = recordsOf(PAYMENT_DLT, orderId, 1);

        assertThat(deadLetters).hasSize(1);
        verify(handler, times(1)).handle(withMessageId(event.messageId()));
    }

    @Test
    void retriesAFailingHandlerThreeTimesThenSendsTheRecordToTheDeadLetterTopic() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> event = seatHeld(orderId, "c-1");
        doThrow(new IllegalStateException("boom")).when(handler).handle(withMessageId(event.messageId()));
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(event));
        recordsOf(INVENTORY_DLT, orderId, 1);

        verify(handler, times(4)).handle(withMessageId(event.messageId()));
    }

    @Test
    void rollsTheInboxRowBackWhenTheHandlerFails() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> event = seatHeld(orderId, "c-1");
        doThrow(new IllegalStateException("boom")).when(handler).handle(withMessageId(event.messageId()));
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(event));
        recordsOf(INVENTORY_DLT, orderId, 1);

        Long inboxRows = jdbc.sql("SELECT count(*) FROM processed_message").query(Long.class).single();

        assertThat(inboxRows).isZero();
    }

    @Test
    void doesNotLetAFailingMessageBlockTheNextOne() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> next = seatHeld(orderId, "c-1");
        send(Topics.INVENTORY_EVENTS, orderId.toString(), "this is not json");
        send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(next));

        await().atMost(LONG_WAIT).untilAsserted(() -> verify(handler).handle(withMessageId(next.messageId())));
    }

    @Test
    void commitsTheOffsetAfterTheHandler() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<SeatHeld> event = seatHeld(orderId, "c-1");
        RecordMetadata sent = send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(event));

        await().atMost(LONG_WAIT).untilAsserted(() ->
            assertThat(committedOffsetOf(sent)).isGreaterThan(sent.offset()));
    }

    @Test
    void commitsTheOffsetOfADeadLetter() {
        UUID orderId = UUID.randomUUID();
        RecordMetadata sent = send(Topics.PAYMENT_EVENTS, orderId.toString(), "this is not json");
        recordsOf(PAYMENT_DLT, orderId, 1);

        await().atMost(LONG_WAIT).untilAsserted(() ->
            assertThat(committedOffsetOf(sent)).isGreaterThan(sent.offset()));
    }

    @Test
    void logLinesOfAMessageCarryItsCorrelationId() {
        UUID orderId = UUID.randomUUID();
        try (LogCapture logs = LogCapture.of("com.ticket.order")) {
            send(Topics.INVENTORY_EVENTS, orderId.toString(), codec.toJson(seatHeld(orderId, "c-log-1")));

            await().atMost(LONG_WAIT).untilAsserted(() ->
                assertThat(logs.mdcValues("correlationId")).contains("c-log-1"));
        }
    }

    @Test
    void printsTheCorrelationIdInTheLogPattern() {
        String pattern = environment.getProperty("logging.pattern.level");

        assertThat(pattern).contains("%X{correlationId");
    }

    private RecordMetadata send(String topic, String key, String value) {
        try {
            return template.send(topic, key, value).get(30, TimeUnit.SECONDS).getRecordMetadata();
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

    private static MessageEnvelope<SeatHeld> seatHeld(UUID orderId, String correlationId) {
        return new MessageEnvelope<>(UUID.randomUUID(), correlationId, MessageTypes.SEAT_HELD,
            Instant.parse("2026-12-01T10:15:30.123Z"),
            new SeatHeld(orderId, "evt-001", "A-12", new BigDecimal("49.90"),
                Instant.parse("2026-12-01T10:25:30.123Z")));
    }

    private static MessageEnvelope<PaymentCompleted> paymentCompleted(UUID orderId, String correlationId) {
        return new MessageEnvelope<>(UUID.randomUUID(), correlationId, MessageTypes.PAYMENT_COMPLETED,
            Instant.parse("2026-12-01T10:15:30.123Z"),
            new PaymentCompleted(orderId, orderId, new BigDecimal("49.90")));
    }

    private static String unknownTypeMessage(UUID orderId) {
        return "{\"messageId\":\"" + UUID.randomUUID() + "\",\"correlationId\":\"c-1\","
            + "\"type\":\"NoSuchMessage\",\"occurredAt\":\"2026-12-01T10:15:30.123Z\","
            + "\"payload\":{\"orderId\":\"" + orderId + "\"}}";
    }
}
