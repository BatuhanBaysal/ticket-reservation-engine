package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ConfirmSeatCommand;
import com.ticket.events.inventory.HoldSeatCommand;
import com.ticket.events.inventory.ReleaseSeatCommand;
import com.ticket.events.payment.ProcessPaymentCommand;
import com.ticket.order.controller.CorrelationIdFilter;
import com.ticket.order.controller.OrderCreatedResponse;
import com.ticket.order.controller.OrderResponse;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.messaging.kafka.DeadLetterTopics;
import com.ticket.order.repository.OrderRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "spring.kafka.admin.auto-create=true",
        "order.consumer.enabled=true",
        "order.consumer.retry-interval=100ms",
        "order.outbox.poller.enabled=true",
        "order.outbox.poller.interval=200ms"})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, OrderFlowResponder.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderFlowKafkaTest {

    private static final String EVENT_ID = "evt-flow";
    private static final Duration LONG_WAIT = Duration.ofSeconds(30);

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private CorrelationIdFilter filter;

    @Autowired
    private OrderRepository orders;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private OrderFlowResponder responder;

    @Autowired
    private KafkaContainer kafka;

    private final JsonMapper mapper = JsonMapper.builder().build();

    private MockMvc mockMvc;
    private Flow confirmed;
    private Flow rejected;
    private Flow declined;
    private Flow repeated;
    private Flow duplicated;
    private Flow waiting;
    private UUID repeatedAnswer;

    @BeforeAll
    void runTheScenarios() throws Exception {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
        confirmed = runConfirmed();
        rejected = runRejected();
        declined = runDeclined();
        repeated = runRepeated();
        duplicated = runDuplicated();
        waiting = runWaiting();
    }

    @Test
    void theOrderEndsConfirmed() {
        assertThat(confirmed.order().status()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void theConfirmedOrderKeepsThePriceOfTheSeat() {
        assertThat(confirmed.order().amount()).isEqualByComparingTo("49.9000");
    }

    @Test
    void sendsTheThreeCommandsInOrder() {
        assertThat(types(confirmed)).containsExactly(
            MessageTypes.HOLD_SEAT_COMMAND, MessageTypes.PROCESS_PAYMENT_COMMAND, MessageTypes.CONFIRM_SEAT_COMMAND);
    }

    @Test
    void sendsEachCommandToItsTopic() {
        assertThat(topics(confirmed)).containsExactly(
            Topics.INVENTORY_COMMANDS, Topics.PAYMENT_COMMANDS, Topics.INVENTORY_COMMANDS);
    }

    @Test
    void usesTheOrderIdAsTheKeyOfEveryCommand() {
        String orderId = confirmed.orderId().toString();

        assertThat(confirmed.commands()).allSatisfy(seen -> assertThat(seen.key()).isEqualTo(orderId));
    }

    @Test
    void carriesTheCorrelationIdOfTheRequestInEveryCommand() {
        assertThat(confirmed.commands()).hasSize(3).allSatisfy(seen ->
            assertThat(seen.envelope().correlationId()).isEqualTo("c-flow-confirmed"));
    }

    @Test
    void sendsCommandsThatTheCodecReads() {
        UUID id = confirmed.orderId();

        List<Object> payloads = confirmed.commands().stream()
            .<Object>map(seen -> seen.envelope().payload())
            .toList();

        assertThat(payloads).containsExactly(
            new HoldSeatCommand(id, EVENT_ID, "A-12"),
            new ProcessPaymentCommand(id, id, OrderFlowResponder.PRICE),
            new ConfirmSeatCommand(id, EVENT_ID, "A-12"));
    }

    @Test
    void theTestConsumerReadEveryCommandWithoutAnError() {
        assertThat(responder.errors()).isEmpty();
    }

    @Test
    void publishesEveryOutboxRow() {
        assertSoftly(softly -> {
            softly.assertThat(confirmed.outboxRows()).isEqualTo(3L);
            softly.assertThat(confirmed.publishedRows()).isEqualTo(3L);
        });
    }

    @Test
    void storesOneInboxRowForEachEvent() {
        assertSoftly(softly -> {
            softly.assertThat(confirmed.eventIds()).hasSize(3);
            softly.assertThat(confirmed.inboxRows()).isEqualTo(3L);
        });
    }

    @Test
    void sendsNothingToADeadLetterTopic() {
        String key = confirmed.orderId().toString();
        String bootstrap = kafka.getBootstrapServers();

        long deadLetters = Stream.of(Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS)
            .flatMap(topic -> TopicReader
                .readFor(bootstrap, DeadLetterTopics.of(topic), Duration.ofSeconds(2)).stream())
            .filter((ConsumerRecord<String, String> record) -> key.equals(record.key()))
            .count();

        assertThat(deadLetters).isZero();
    }

    @Test
    void anUnavailableSeatCancelsTheOrder() {
        assertSoftly(softly -> {
            softly.assertThat(rejected.order().status()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(rejected.order().cancelReason()).isEqualTo(CancelReason.SEAT_UNAVAILABLE);
        });
    }

    @Test
    void anUnavailableSeatSendsOnlyTheHoldCommand() {
        assertSoftly(softly -> {
            softly.assertThat(types(rejected)).containsExactly(MessageTypes.HOLD_SEAT_COMMAND);
            softly.assertThat(rejected.outboxRows()).isEqualTo(1L);
        });
    }

    @Test
    void aDeclinedPaymentCancelsTheOrder() {
        assertSoftly(softly -> {
            softly.assertThat(declined.order().status()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(declined.order().cancelReason()).isEqualTo(CancelReason.PAYMENT_DECLINED);
        });
    }

    @Test
    void aDeclinedPaymentSendsReleaseSeatCommand() {
        assertThat(types(declined)).containsExactly(
            MessageTypes.HOLD_SEAT_COMMAND, MessageTypes.PROCESS_PAYMENT_COMMAND, MessageTypes.RELEASE_SEAT_COMMAND);
    }

    @Test
    void theReleaseCommandGoesToInventoryWithTheOrderIdAsKey() {
        OrderFlowResponder.Seen release = declined.commands().get(2);

        assertSoftly(softly -> {
            softly.assertThat(release.topic()).isEqualTo(Topics.INVENTORY_COMMANDS);
            softly.assertThat(release.key()).isEqualTo(declined.orderId().toString());
            softly.assertThat(release.envelope().payload())
                .isEqualTo(new ReleaseSeatCommand(declined.orderId(), EVENT_ID, OrderFlowResponder.DECLINED));
        });
    }

    @Test
    void aDeclinedPaymentWritesNoConfirmCommand() {
        assertSoftly(softly -> {
            softly.assertThat(types(declined)).doesNotContain(MessageTypes.CONFIRM_SEAT_COMMAND);
            softly.assertThat(declined.outboxRows()).isEqualTo(3L);
        });
    }

    @Test
    void theDeclinedOrderKeepsItsAmount() {
        assertThat(declined.order().amount()).isEqualByComparingTo("49.9000");
    }

    @Test
    void theSameRequestTwiceGivesTheSameOrderId() {
        assertThat(repeatedAnswer).isEqualTo(repeated.orderId());
    }

    @Test
    void theSameRequestTwiceSendsOneHoldCommand() {
        long holds = types(repeated).stream().filter(MessageTypes.HOLD_SEAT_COMMAND::equals).count();

        assertThat(holds).isEqualTo(1L);
    }

    @Test
    void theSameRequestTwiceWritesThreeCommandsInTotal() {
        assertSoftly(softly -> {
            softly.assertThat(repeated.order().status()).isEqualTo(OrderStatus.CONFIRMED);
            softly.assertThat(repeated.outboxRows()).isEqualTo(3L);
        });
    }

    @Test
    void duplicatedEventsEndConfirmed() {
        assertThat(duplicated.order().status()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void theTestConsumerSentEachEventTwice() {
        assertSoftly(softly -> {
            softly.assertThat(duplicated.eventIds()).hasSize(6);
            softly.assertThat(duplicated.eventIds().stream().distinct().count()).isEqualTo(3L);
        });
    }

    @Test
    void duplicatedEventsWriteEachCommandOnce() {
        assertSoftly(softly -> {
            softly.assertThat(duplicated.outboxRows()).isEqualTo(3L);
            softly.assertThat(types(duplicated)).containsExactly(
                MessageTypes.HOLD_SEAT_COMMAND,
                MessageTypes.PROCESS_PAYMENT_COMMAND,
                MessageTypes.CONFIRM_SEAT_COMMAND);
        });
    }

    @Test
    void duplicatedEventsLeaveOneInboxRowEach() {
        assertThat(duplicated.inboxRows()).isEqualTo(3L);
    }

    @Test
    void anOrderWithoutAPaymentAnswerStaysAwaitingPayment() {
        assertThat(waiting.order().status()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
    }

    @Test
    void theWaitingOrderHasAnAmount() {
        assertThat(waiting.order().amount()).isEqualByComparingTo("49.9000");
    }

    @Test
    void theWaitingOrderHasOneAttemptAndADeadlineThirtySecondsAhead() {
        Order stored = waiting.stored();

        assertSoftly(softly -> {
            softly.assertThat(stored.getPaymentAttempts()).isEqualTo(1);
            softly.assertThat(stored.getPaymentDeadline())
                .isBetween(waiting.takenAt(), waiting.takenAt().plusSeconds(31));
        });
    }

    @Test
    void theWaitingOrderWritesOnlyTwoCommands() {
        assertSoftly(softly -> {
            softly.assertThat(waiting.outboxRows()).isEqualTo(2L);
            softly.assertThat(types(waiting)).containsExactly(
                MessageTypes.HOLD_SEAT_COMMAND, MessageTypes.PROCESS_PAYMENT_COMMAND);
        });
    }

    private Flow runConfirmed() throws Exception {
        UUID id = create("key-flow-confirmed", "A-12", "c-flow-confirmed");
        awaitStatus(id, OrderStatus.CONFIRMED);
        return snapshot(id);
    }

    private Flow runRejected() throws Exception {
        UUID id = create("key-flow-rejected", OrderFlowResponder.TAKEN, "c-flow-rejected");
        awaitStatus(id, OrderStatus.CANCELLED);
        return snapshot(id);
    }

    private Flow runDeclined() throws Exception {
        UUID id = create("key-flow-declined", OrderFlowResponder.DECLINED, "c-flow-declined");
        awaitStatus(id, OrderStatus.CANCELLED);
        await().atMost(LONG_WAIT).until(() -> responder.commandsOf(id).size() == 3);
        return snapshot(id);
    }

    private Flow runRepeated() throws Exception {
        UUID id = create("key-flow-repeated", "ONCE", "c-flow-repeated");
        repeatedAnswer = create("key-flow-repeated", "ONCE", "c-flow-repeated");
        awaitStatus(id, OrderStatus.CONFIRMED);
        return snapshot(id);
    }

    private Flow runDuplicated() throws Exception {
        UUID id = create("key-flow-duplicated", OrderFlowResponder.DUPLICATED, "c-flow-duplicated");
        awaitStatus(id, OrderStatus.CONFIRMED);
        awaitSteady(() -> outboxRows(id) == 3L, Duration.ofSeconds(2));
        return snapshot(id);
    }

    private Flow runWaiting() throws Exception {
        UUID id = create("key-flow-waiting", OrderFlowResponder.NO_PAYMENT, "c-flow-waiting");
        awaitStatus(id, OrderStatus.AWAITING_PAYMENT);
        awaitSteady(() -> read(id).status() == OrderStatus.AWAITING_PAYMENT, Duration.ofSeconds(3));
        return snapshot(id);
    }

    private UUID create(String key, String seatId, String correlationId) throws Exception {
        MvcResult result = mockMvc.perform(post("/orders")
                .header("Idempotency-Key", key)
                .header("X-Customer-Id", "cust-flow")
                .header("X-Correlation-Id", correlationId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventId\":\"" + EVENT_ID + "\",\"seatId\":\"" + seatId + "\"}"))
            .andExpect(status().isAccepted())
            .andReturn();
        return mapper.readValue(result.getResponse().getContentAsString(), OrderCreatedResponse.class).orderId();
    }

    private OrderResponse read(UUID orderId) throws Exception {
        MvcResult result = mockMvc.perform(get("/orders/" + orderId)).andExpect(status().isOk()).andReturn();
        return mapper.readValue(result.getResponse().getContentAsString(), OrderResponse.class);
    }

    private void awaitStatus(UUID orderId, OrderStatus expected) {
        await().atMost(LONG_WAIT).pollInterval(Duration.ofMillis(200))
            .until(() -> read(orderId).status() == expected);
    }

    private void awaitSteady(Callable<Boolean> condition, Duration steadyFor) {
        await().during(steadyFor).atMost(steadyFor.plusSeconds(10)).until(condition);
    }

    private Flow snapshot(UUID orderId) throws Exception {
        await().atMost(LONG_WAIT).until(() -> publishedRows(orderId) == outboxRows(orderId));
        List<UUID> eventIds = responder.eventIdsOf(orderId);
        return new Flow(
            orderId,
            Instant.now(),
            read(orderId),
            orders.findById(orderId).orElseThrow(),
            responder.commandsOf(orderId),
            eventIds,
            outboxRows(orderId),
            publishedRows(orderId),
            inboxRows(eventIds));
    }

    private long outboxRows(UUID orderId) {
        return jdbc.sql("SELECT count(*) FROM outbox_event WHERE message_key = :key")
            .param("key", orderId.toString())
            .query(Long.class)
            .single();
    }

    private long publishedRows(UUID orderId) {
        return jdbc.sql("SELECT count(*) FROM outbox_event WHERE message_key = :key AND published_at IS NOT NULL")
            .param("key", orderId.toString())
            .query(Long.class)
            .single();
    }

    private long inboxRows(List<UUID> eventIds) {
        List<UUID> distinct = eventIds.stream().distinct().toList();
        if (distinct.isEmpty()) {
            return 0L;
        }
        return jdbc.sql("SELECT count(*) FROM processed_message WHERE message_id IN (:ids)")
            .param("ids", distinct)
            .query(Long.class)
            .single();
    }

    private static List<String> types(Flow flow) {
        return flow.commands().stream().map(seen -> seen.envelope().type()).toList();
    }

    private static List<String> topics(Flow flow) {
        return flow.commands().stream().map(OrderFlowResponder.Seen::topic).toList();
    }

    private record Flow(
        UUID orderId,
        Instant takenAt,
        OrderResponse order,
        Order stored,
        List<OrderFlowResponder.Seen> commands,
        List<UUID> eventIds,
        long outboxRows,
        long publishedRows,
        long inboxRows) {
    }
}
