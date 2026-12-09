package com.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.payment.PaymentCancelled;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.payment.domain.Payment;
import com.ticket.payment.messaging.outbox.OutboxPoller;
import com.ticket.payment.messaging.outbox.OutboxWriter;
import com.ticket.payment.repository.PaymentRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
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
import org.testcontainers.kafka.KafkaContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "spring.kafka.admin.auto-create=true",
        "spring.kafka.producer.properties.max.block.ms=2000",
        "payment.outbox.poller.send-timeout=2s"})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OutboxPollerTest {

    private static final BigDecimal AMOUNT = new BigDecimal("49.9000");
    private static final Instant NOW = Instant.parse("2026-12-09T10:15:30.123Z");
    private static final String INVALID_TOPIC = "invalid topic";
    private static final Duration LONG_WAIT = Duration.ofSeconds(30);
    private static final Duration QUIET_WAIT = Duration.ofSeconds(3);

    @Autowired
    private OutboxPoller poller;

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private PaymentRepository payments;

    @Autowired
    private MessageCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private KafkaContainer kafka;

    private TransactionTemplate transaction;

    @BeforeEach
    void emptyTheTables() {
        jdbc.sql("DELETE FROM outbox_event").update();
        jdbc.sql("DELETE FROM payment").update();
        transaction = new TransactionTemplate(transactionManager);
    }

    @Test
    void sendsTheRowToThePaymentEventsTopic() {
        UUID orderId = UUID.randomUUID();
        writeRow(completed(orderId, AMOUNT), orderId);

        poller.publishBatch();

        assertThat(recordsOf(Topics.PAYMENT_EVENTS, orderId, 1)).hasSize(1);
    }

    @Test
    void sendsEachTypeOfPaymentEvent() {
        UUID orderId = UUID.randomUUID();
        writeRow(completed(orderId, AMOUNT), orderId);
        writeRow(declined(orderId), orderId);
        writeRow(cancelled(orderId), orderId);
        poller.publishBatch();

        List<String> types = recordsOf(Topics.PAYMENT_EVENTS, orderId, 3).stream()
            .map(record -> codec.fromJson(record.value()).type())
            .toList();

        assertThat(types).containsExactly(
            MessageTypes.PAYMENT_COMPLETED, MessageTypes.PAYMENT_DECLINED, MessageTypes.PAYMENT_CANCELLED);
    }

    @Test
    void sendsTheEnvelopeAsTheValue() {
        UUID orderId = UUID.randomUUID();
        MessageEnvelope<PaymentCompleted> envelope = completed(orderId, AMOUNT);
        writeRow(envelope, orderId);
        poller.publishBatch();

        MessageEnvelope<?> received =
            codec.fromJson(recordsOf(Topics.PAYMENT_EVENTS, orderId, 1).get(0).value());

        assertThat(received).isEqualTo(envelope);
    }

    @Test
    void marksTheRowAsPublished() {
        writeNewRow();

        poller.publishBatch();

        assertThat(count("SELECT count(*) FROM outbox_event WHERE published_at IS NOT NULL")).isEqualTo(1L);
    }

    @Test
    void returnsTheNumberOfPublishedRows() {
        writeRows(3);

        int published = poller.publishBatch();

        assertThat(published).isEqualTo(3);
    }

    @Test
    void publishesNothingWhenThereAreNoRows() {
        int published = poller.publishBatch();

        assertThat(published).isZero();
    }

    @Test
    void ignoresRowsThatArePublishedAlready() {
        UUID orderId = UUID.randomUUID();
        String payload = codec.toJson(completed(orderId, AMOUNT));
        OutboxFixtures.insert(jdbc, orderId, Topics.PAYMENT_EVENTS, orderId.toString(), payload,
            Instant.now().minus(Duration.ofMinutes(5)), Instant.now().minus(Duration.ofMinutes(4)));

        int published = poller.publishBatch();

        assertThat(published).isZero();
    }

    @Test
    void publishesAtMostOneHundredRowsInOneRun() {
        writeRows(120);

        int published = poller.publishBatch();

        assertSoftly(softly -> {
            softly.assertThat(published).isEqualTo(100);
            softly.assertThat(count("SELECT count(*) FROM outbox_event WHERE published_at IS NULL")).isEqualTo(20L);
        });
    }

    @Test
    void keepsTheOrderOfOneKey() {
        UUID orderId = UUID.randomUUID();
        List<BigDecimal> amounts = List.of(
            new BigDecimal("10.0000"), new BigDecimal("20.0000"), new BigDecimal("30.0000"),
            new BigDecimal("40.0000"), new BigDecimal("50.0000"));
        amounts.forEach(amount -> writeRow(completed(orderId, amount), orderId));
        poller.publishBatch();

        List<BigDecimal> received = recordsOf(Topics.PAYMENT_EVENTS, orderId, amounts.size()).stream()
            .map(this::amountOf)
            .toList();

        assertThat(received).containsExactlyElementsOf(amounts);
    }

    @Test
    void twoPollersAtTheSameTimePublishEachRowOnce() {
        List<UUID> orderIds = writeRows(200);
        Callable<Integer> run = poller::publishBatch;

        List<Integer> published = ConcurrentRunner.runTogether(List.of(run, run));

        Set<String> keys = orderIds.stream().map(UUID::toString).collect(Collectors.toSet());
        Map<String, Long> perKey = TopicReader
            .readFor(kafka.getBootstrapServers(), Topics.PAYMENT_EVENTS, Duration.ofSeconds(5))
            .stream()
            .filter(record -> keys.contains(record.key()))
            .collect(Collectors.groupingBy(ConsumerRecord::key, Collectors.counting()));
        assertSoftly(softly -> {
            softly.assertThat(published.stream().mapToInt(Integer::intValue).sum()).isEqualTo(200);
            softly.assertThat(perKey).hasSize(200);
            softly.assertThat(perKey.values()).allMatch(count -> count == 1L);
        });
    }

    @Test
    void publishesNoMessageWhenAnExceptionFollowsThePaymentInsert() {
        UUID orderId = UUID.randomUUID();
        Payment payment = Payment.charged(UUID.randomUUID(), orderId, AMOUNT, NOW);
        Consumer<TransactionStatus> insertThenFail = status -> {
            payments.save(payment);
            writer.write(Topics.PAYMENT_EVENTS, orderId.toString(), completed(orderId, AMOUNT));
            throw new IllegalStateException("boom");
        };
        catchThrowable(() -> transaction.executeWithoutResult(insertThenFail));

        int published = poller.publishBatch();

        List<ConsumerRecord<String, String>> records = TopicReader
            .readFor(kafka.getBootstrapServers(), Topics.PAYMENT_EVENTS, QUIET_WAIT)
            .stream()
            .filter(record -> orderId.toString().equals(record.key()))
            .toList();
        assertSoftly(softly -> {
            softly.assertThat(published).isZero();
            softly.assertThat(records).isEmpty();
            softly.assertThat(count("SELECT count(*) FROM payment")).isZero();
        });
    }

    @Test
    void commitsTheRowsSentBeforeAFailedSend() {
        RowsAroundAFailure rows = insertRowsAroundAFailure();

        int published = poller.publishBatch();

        Boolean firstIsPublished = jdbc
            .sql("SELECT published_at IS NOT NULL FROM outbox_event WHERE id = :id")
            .param("id", rows.first())
            .query(Boolean.class)
            .single();
        assertSoftly(softly -> {
            softly.assertThat(published).isEqualTo(1);
            softly.assertThat(firstIsPublished).isTrue();
        });
    }

    @Test
    void keepsTheFailedRowAndTheLaterRowsUnpublished() {
        RowsAroundAFailure rows = insertRowsAroundAFailure();

        poller.publishBatch();

        List<UUID> unpublished = jdbc
            .sql("SELECT id FROM outbox_event WHERE published_at IS NULL ORDER BY created_at")
            .query(UUID.class)
            .list();
        assertThat(unpublished).containsExactly(rows.failing(), rows.last());
    }

    private RowsAroundAFailure insertRowsAroundAFailure() {
        UUID first = UUID.randomUUID();
        UUID failing = UUID.randomUUID();
        UUID last = UUID.randomUUID();
        insertRow(first, Topics.PAYMENT_EVENTS, Instant.now().minus(Duration.ofMinutes(3)));
        insertRow(failing, INVALID_TOPIC, Instant.now().minus(Duration.ofMinutes(2)));
        insertRow(last, Topics.PAYMENT_EVENTS, Instant.now().minus(Duration.ofMinutes(1)));
        return new RowsAroundAFailure(first, failing, last);
    }

    private void insertRow(UUID id, String topic, Instant createdAt) {
        String payload = codec.toJson(completed(id, AMOUNT));
        OutboxFixtures.insert(jdbc, id, topic, id.toString(), payload, createdAt, null);
    }

    private UUID writeNewRow() {
        UUID orderId = UUID.randomUUID();
        writeRow(completed(orderId, AMOUNT), orderId);
        return orderId;
    }

    private void writeRow(MessageEnvelope<?> envelope, UUID orderId) {
        transaction.executeWithoutResult(
            status -> writer.write(Topics.PAYMENT_EVENTS, orderId.toString(), envelope));
    }

    private List<UUID> writeRows(int count) {
        List<UUID> orderIds = IntStream.range(0, count).mapToObj(number -> UUID.randomUUID()).toList();
        transaction.executeWithoutResult(status -> orderIds.forEach(orderId ->
            writer.write(Topics.PAYMENT_EVENTS, orderId.toString(), completed(orderId, AMOUNT))));
        return orderIds;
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

    private BigDecimal amountOf(ConsumerRecord<String, String> record) {
        PaymentCompleted payload = (PaymentCompleted) codec.fromJson(record.value()).payload();
        return payload.amount();
    }

    private Long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private static MessageEnvelope<PaymentCompleted> completed(UUID orderId, BigDecimal amount) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-test", MessageTypes.PAYMENT_COMPLETED, NOW,
            new PaymentCompleted(orderId, orderId, amount));
    }

    private static MessageEnvelope<PaymentDeclined> declined(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-test", MessageTypes.PAYMENT_DECLINED, NOW,
            new PaymentDeclined(orderId, orderId, "CARD_DECLINED"));
    }

    private static MessageEnvelope<PaymentCancelled> cancelled(UUID orderId) {
        return new MessageEnvelope<>(UUID.randomUUID(), "c-test", MessageTypes.PAYMENT_CANCELLED, NOW,
            new PaymentCancelled(orderId, orderId, PaymentCancelled.REFUNDED));
    }

    private record RowsAroundAFailure(UUID first, UUID failing, UUID last) {
    }
}
