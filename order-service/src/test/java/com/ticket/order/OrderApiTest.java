package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.HoldSeatCommand;
import com.ticket.order.controller.CorrelationIds;
import com.ticket.order.controller.CorrelationIdFilter;
import com.ticket.order.controller.OrderCreatedResponse;

import java.io.UnsupportedEncodingException;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OrderApiTest {

    private static final String EVENT_ID = "evt-001";
    private static final String SEAT_ID = "A-12";

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private CorrelationIdFilter filter;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MessageCodec codec;

    private final JsonMapper mapper = JsonMapper.builder().build();

    private MockMvc mockMvc;

    @BeforeEach
    void emptyTheTablesAndBuildMockMvc() {
        jdbc.sql("DELETE FROM outbox_event").update();
        jdbc.sql("DELETE FROM orders").update();
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    }

    @Test
    void createsAPendingOrder() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));

        var order = jdbc.sql("SELECT idempotency_key, customer_id, event_id, seat_id, status FROM orders")
            .query()
            .singleRow();
        assertSoftly(softly -> {
            softly.assertThat(order.get("idempotency_key")).isEqualTo("key-1");
            softly.assertThat(order.get("customer_id")).isEqualTo("cust-1");
            softly.assertThat(order.get("event_id")).isEqualTo(EVENT_ID);
            softly.assertThat(order.get("seat_id")).isEqualTo(SEAT_ID);
            softly.assertThat(order.get("status")).isEqualTo("PENDING");
        });
    }

    @Test
    void answersAcceptedWithTheOrderId() throws Exception {
        MvcResult result = mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID))
            .andExpect(status().isAccepted())
            .andReturn();

        UUID stored = jdbc.sql("SELECT id FROM orders").query(UUID.class).single();

        assertThat(orderIdOf(result)).isEqualTo(stored);
    }

    @Test
    void setsTheLocationHeader() throws Exception {
        MvcResult result = mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID)).andReturn();

        String location = result.getResponse().getHeader("Location");

        assertThat(location).isEqualTo("/orders/" + orderIdOf(result));
    }

    @Test
    void writesOneHoldSeatCommandToTheOutbox() throws Exception {
        MvcResult result = mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID)).andReturn();
        UUID orderId = orderIdOf(result);

        List<OutboxRow> rows = outboxRows();

        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(Topics.INVENTORY_COMMANDS);
            assertThat(row.key()).isEqualTo(orderId.toString());
            assertThat(row.envelope().type()).isEqualTo(MessageTypes.HOLD_SEAT_COMMAND);
            assertThat(row.envelope().payload()).isEqualTo(new HoldSeatCommand(orderId, EVENT_ID, SEAT_ID));
        });
    }

    @Test
    void usesTheCorrelationIdOfTheRequest() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID).header("X-Correlation-Id", "c-api-1"));

        assertThat(outboxRows()).singleElement().satisfies(row ->
            assertThat(row.envelope().correlationId()).isEqualTo("c-api-1"));
    }

    @Test
    void createsACorrelationIdWhenTheHeaderIsMissing() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));

        assertThat(outboxRows()).singleElement().satisfies(row ->
            assertThat(CorrelationIds.isValid(row.envelope().correlationId())).isTrue());
    }

    @Test
    void createsACorrelationIdWhenTheHeaderIsInvalid() throws Exception {
        String invalid = "not a valid id";
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID).header("X-Correlation-Id", invalid));

        assertThat(outboxRows()).singleElement().satisfies(row -> {
            assertThat(row.envelope().correlationId()).isNotEqualTo(invalid);
            assertThat(CorrelationIds.isValid(row.envelope().correlationId())).isTrue();
        });
    }

    @Test
    void givesTheSameAnswerForTheSameRequestTwice() throws Exception {
        MvcResult first = mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID)).andReturn();
        MvcResult second = mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID)).andReturn();

        assertSoftly(softly -> {
            softly.assertThat(first.getResponse().getStatus()).isEqualTo(202);
            softly.assertThat(second.getResponse().getStatus()).isEqualTo(202);
            try {
                softly.assertThat(second.getResponse().getContentAsString())
                    .isEqualTo(first.getResponse().getContentAsString());
            } catch (UnsupportedEncodingException e) {
                throw new RuntimeException(e);
            }
            softly.assertThat(second.getResponse().getHeader("Location"))
                .isEqualTo(first.getResponse().getHeader("Location"));
        });
    }

    @Test
    void createsOneOrderForTheSameRequestTwice() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));

        assertThat(count("SELECT count(*) FROM orders")).isEqualTo(1L);
    }

    @Test
    void writesOneCommandForTheSameRequestTwice() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));

        assertThat(count("SELECT count(*) FROM outbox_event")).isEqualTo(1L);
    }

    @Test
    void answers422ForTheSameKeyWithAnotherCustomer() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));

        mockMvc.perform(create("key-1", "cust-2", EVENT_ID, SEAT_ID))
            .andExpect(status().is(422))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void answers422ForTheSameKeyWithAnotherEvent() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));

        mockMvc.perform(create("key-1", "cust-1", "evt-002", SEAT_ID)).andExpect(status().is(422));
    }

    @Test
    void answers422ForTheSameKeyWithAnotherSeat() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));

        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, "B-1")).andExpect(status().is(422));
    }

    @Test
    void createsNothingForAReusedKey() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, SEAT_ID));
        mockMvc.perform(create("key-1", "cust-2", EVENT_ID, SEAT_ID));

        assertSoftly(softly -> {
            softly.assertThat(count("SELECT count(*) FROM orders")).isEqualTo(1L);
            softly.assertThat(count("SELECT count(*) FROM outbox_event")).isEqualTo(1L);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twentyRequestsWithTheSameKeyAtTheSameMomentCreateOneOrder(RepetitionInfo repetition) {
        String key = "key-" + repetition.getCurrentRepetition();
        Callable<MvcResult> request = () -> mockMvc.perform(create(key, "cust-1", EVENT_ID, SEAT_ID)).andReturn();

        List<MvcResult> results = ConcurrentRunner.runTogether(Collections.nCopies(20, request));

        Set<Integer> statuses = results.stream()
            .map(result -> result.getResponse().getStatus())
            .collect(Collectors.toSet());
        Set<UUID> orderIds = results.stream().map(this::unchecked).collect(Collectors.toSet());
        assertSoftly(softly -> {
            softly.assertThat(statuses).containsExactly(202);
            softly.assertThat(orderIds).hasSize(1);
            softly.assertThat(count("SELECT count(*) FROM orders WHERE idempotency_key = '" + key + "'"))
                .isEqualTo(1L);
            softly.assertThat(count("SELECT count(*) FROM outbox_event")).isEqualTo(1L);
        });
    }

    @Test
    void twentyRequestsWithDifferentKeysCreateTwentyOrders() {
        List<Callable<MvcResult>> requests = IntStream.range(0, 20)
            .<Callable<MvcResult>>mapToObj(number -> () ->
                mockMvc.perform(create("key-" + number, "cust-1", EVENT_ID, SEAT_ID)).andReturn())
            .toList();

        List<MvcResult> results = ConcurrentRunner.runTogether(requests);

        Set<Integer> statuses = results.stream()
            .map(result -> result.getResponse().getStatus())
            .collect(Collectors.toSet());
        assertSoftly(softly -> {
            softly.assertThat(statuses).containsExactly(202);
            softly.assertThat(count("SELECT count(*) FROM orders")).isEqualTo(20L);
            softly.assertThat(count("SELECT count(*) FROM outbox_event")).isEqualTo(20L);
        });
    }

    @Test
    void answers400ForAMissingIdempotencyKey() throws Exception {
        mockMvc.perform(post("/orders")
                .header("X-Customer-Id", "cust-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(EVENT_ID, SEAT_ID)))
            .andExpect(status().isBadRequest());
    }

    @Test
    void answers400ForAMissingCustomerId() throws Exception {
        mockMvc.perform(post("/orders")
                .header("Idempotency-Key", "key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(EVENT_ID, SEAT_ID)))
            .andExpect(status().isBadRequest());
    }

    @Test
    void answers400ForABlankIdempotencyKey() throws Exception {
        mockMvc.perform(create(" ", "cust-1", EVENT_ID, SEAT_ID)).andExpect(status().isBadRequest());
    }

    @Test
    void answers400ForAnIdempotencyKeyOfSixtyFiveCharacters() throws Exception {
        mockMvc.perform(create("k".repeat(65), "cust-1", EVENT_ID, SEAT_ID)).andExpect(status().isBadRequest());
    }

    @Test
    void acceptsAnIdempotencyKeyOfSixtyFourCharacters() throws Exception {
        mockMvc.perform(create("k".repeat(64), "cust-1", EVENT_ID, SEAT_ID)).andExpect(status().isAccepted());
    }

    @Test
    void answers400ForAMissingEventId() throws Exception {
        mockMvc.perform(post("/orders")
                .header("Idempotency-Key", "key-1")
                .header("X-Customer-Id", "cust-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"seatId\":\"A-12\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void answers400ForABlankSeatId() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", EVENT_ID, " ")).andExpect(status().isBadRequest());
    }

    @Test
    void answers400ForAnEventIdOfSixtyFiveCharacters() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", "e".repeat(65), SEAT_ID)).andExpect(status().isBadRequest());
    }

    @Test
    void answers400ForMalformedJson() throws Exception {
        mockMvc.perform(post("/orders")
                .header("Idempotency-Key", "key-1")
                .header("X-Customer-Id", "cust-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not json"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void answers400ForAMissingBody() throws Exception {
        mockMvc.perform(post("/orders")
                .header("Idempotency-Key", "key-1")
                .header("X-Customer-Id", "cust-1")
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isBadRequest());
    }

    @Test
    void answersTheErrorAsProblemDetail() throws Exception {
        MvcResult result = mockMvc.perform(create(" ", "cust-1", EVENT_ID, SEAT_ID))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andReturn();

        Problem problem = mapper.readValue(result.getResponse().getContentAsString(), Problem.class);

        assertThat(problem.status()).isEqualTo(400);
    }

    @Test
    void createsNothingForAnInvalidRequest() throws Exception {
        mockMvc.perform(create(" ", "cust-1", EVENT_ID, SEAT_ID));

        assertSoftly(softly -> {
            softly.assertThat(count("SELECT count(*) FROM orders")).isZero();
            softly.assertThat(count("SELECT count(*) FROM outbox_event")).isZero();
        });
    }

    @Test
    void answers415ForAnUnsupportedMediaType() throws Exception {
        mockMvc.perform(post("/orders")
                .header("Idempotency-Key", "key-1")
                .header("X-Customer-Id", "cust-1")
                .contentType(MediaType.TEXT_PLAIN)
                .content("eventId=evt-001"))
            .andExpect(status().isUnsupportedMediaType())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void answers405ForGet() throws Exception {
        mockMvc.perform(get("/orders"))
            .andExpect(status().isMethodNotAllowed())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    private UUID orderIdOf(MvcResult result) throws Exception {
        return mapper.readValue(result.getResponse().getContentAsString(), OrderCreatedResponse.class).orderId();
    }

    private UUID unchecked(MvcResult result) {
        try {
            return orderIdOf(result);
        } catch (Exception e) {
            throw new IllegalStateException("The answer has no order id", e);
        }
    }

    private List<OutboxRow> outboxRows() {
        return jdbc.sql("""
                SELECT topic, message_key, CAST(payload AS text) AS payload
                FROM outbox_event ORDER BY created_at
                """)
            .query((resultSet, rowNumber) -> new OutboxRow(
                resultSet.getString("topic"),
                resultSet.getString("message_key"),
                codec.fromJson(resultSet.getString("payload"))))
            .list();
    }

    private Long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private static MockHttpServletRequestBuilder create(String key, String customer, String eventId, String seatId) {
        return post("/orders")
            .header("Idempotency-Key", key)
            .header("X-Customer-Id", customer)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body(eventId, seatId));
    }

    private static String body(String eventId, String seatId) {
        return "{\"eventId\":\"" + eventId + "\",\"seatId\":\"" + seatId + "\"}";
    }

    private record OutboxRow(String topic, String key, MessageEnvelope<?> envelope) {
    }

    private record Problem(int status, String detail) {
    }
}
