package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.order.controller.CorrelationIdFilter;
import com.ticket.order.controller.CorrelationIds;
import com.ticket.order.controller.OrderCreatedResponse;
import com.ticket.order.controller.OrderResponse;
import com.ticket.order.domain.CancelReason;
import com.ticket.order.domain.Order;
import com.ticket.order.domain.OrderStatus;
import com.ticket.order.repository.OrderRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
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
class OrderQueryApiTest {

    private static final String HEADER = "X-Correlation-Id";
    private static final BigDecimal PRICE = new BigDecimal("49.9000");
    private static final Instant DEADLINE = Instant.parse("2026-12-04T10:15:30Z");

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private CorrelationIdFilter filter;

    @Autowired
    private OrderRepository orders;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MessageCodec codec;

    @Autowired
    private Environment environment;

    private final JsonMapper mapper = JsonMapper.builder().build();

    private MockMvc mockMvc;

    @BeforeEach
    void emptyTheTablesAndBuildMockMvc() {
        jdbc.sql("DELETE FROM outbox_event").update();
        jdbc.sql("DELETE FROM orders").update();
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    }

    @Test
    void returnsAPendingOrder() throws Exception {
        Order order = orders.saveAndFlush(pending());

        OrderResponse response = read(order.getId());

        assertSoftly(softly -> {
            softly.assertThat(response.orderId()).isEqualTo(order.getId());
            softly.assertThat(response.status()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(response.cancelReason()).isNull();
            softly.assertThat(response.eventId()).isEqualTo("evt-001");
            softly.assertThat(response.seatId()).isEqualTo("A-12");
            softly.assertThat(response.amount()).isNull();
        });
    }

    @Test
    void returnsAnOrderThatAwaitsPayment() throws Exception {
        Order order = pending();
        order.awaitPayment(PRICE, DEADLINE);
        orders.saveAndFlush(order);

        OrderResponse response = read(order.getId());

        assertSoftly(softly -> {
            softly.assertThat(response.status()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            softly.assertThat(response.amount()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void returnsAConfirmedOrder() throws Exception {
        Order order = pending();
        order.awaitPayment(PRICE, DEADLINE);
        order.confirm();
        orders.saveAndFlush(order);

        OrderResponse response = read(order.getId());

        assertThat(response.status()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void returnsACancelledOrderWithItsReason() throws Exception {
        Order order = pending();
        order.cancel(CancelReason.SEAT_UNAVAILABLE);
        orders.saveAndFlush(order);

        OrderResponse response = read(order.getId());

        assertSoftly(softly -> {
            softly.assertThat(response.status()).isEqualTo(OrderStatus.CANCELLED);
            softly.assertThat(response.cancelReason()).isEqualTo(CancelReason.SEAT_UNAVAILABLE);
        });
    }

    @Test
    void returnsTheCurrentStateAfterAChange() throws Exception {
        Order saved = orders.saveAndFlush(pending());
        OrderStatus before = read(saved.getId()).status();
        saved.awaitPayment(PRICE, DEADLINE);
        orders.saveAndFlush(saved);

        OrderStatus after = read(saved.getId()).status();

        assertSoftly(softly -> {
            softly.assertThat(before).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(after).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        });
    }

    @Test
    void returnsTheOrderThatPostCreated() throws Exception {
        MvcResult created = mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12")).andReturn();
        String location = created.getResponse().getHeader("Location");

        MvcResult result = mockMvc.perform(get(location)).andExpect(status().isOk()).andReturn();

        OrderResponse response = mapper.readValue(result.getResponse().getContentAsString(), OrderResponse.class);
        assertSoftly(softly -> {
            try {
                softly.assertThat(response.orderId()).isEqualTo(orderIdOf(created));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            softly.assertThat(response.status()).isEqualTo(OrderStatus.PENDING);
            softly.assertThat(response.eventId()).isEqualTo("evt-001");
        });
    }

    @Test
    void answersWithJson() throws Exception {
        Order order = orders.saveAndFlush(pending());

        mockMvc.perform(get("/orders/" + order.getId()))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
    }

    @Test
    void answers404ForAnUnknownOrder() throws Exception {
        mockMvc.perform(get("/orders/" + UUID.randomUUID()))
            .andExpect(status().isNotFound())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void answers404AsProblemDetailWithTheId() throws Exception {
        UUID unknown = UUID.randomUUID();
        MvcResult result = mockMvc.perform(get("/orders/" + unknown)).andReturn();

        Problem problem = mapper.readValue(result.getResponse().getContentAsString(), Problem.class);

        assertSoftly(softly -> {
            softly.assertThat(problem.status()).isEqualTo(404);
            softly.assertThat(problem.detail()).isEqualTo("Unknown order " + unknown);
        });
    }

    @Test
    void answers400ForAnInvalidId() throws Exception {
        mockMvc.perform(get("/orders/abc"))
            .andExpect(status().isBadRequest())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void answers400ForANumericId() throws Exception {
        mockMvc.perform(get("/orders/123")).andExpect(status().isBadRequest());
    }

    @Test
    void answers400AsProblemDetail() throws Exception {
        MvcResult result = mockMvc.perform(get("/orders/abc")).andReturn();

        Problem problem = mapper.readValue(result.getResponse().getContentAsString(), Problem.class);

        assertThat(problem.status()).isEqualTo(400);
    }

    @Test
    void returnsAValidCorrelationIdAsItIs() throws Exception {
        Order order = orders.saveAndFlush(pending());

        mockMvc.perform(get("/orders/" + order.getId()).header(HEADER, "c-api-1"))
            .andExpect(header().string(HEADER, "c-api-1"));
    }

    @Test
    void createsACorrelationIdWhenTheHeaderIsMissing() throws Exception {
        Order order = orders.saveAndFlush(pending());

        MvcResult result = mockMvc.perform(get("/orders/" + order.getId())).andReturn();

        assertThat(CorrelationIds.isValid(result.getResponse().getHeader(HEADER))).isTrue();
    }

    @Test
    void createsACorrelationIdWhenTheHeaderIsInvalid() throws Exception {
        Order order = orders.saveAndFlush(pending());

        MvcResult result = mockMvc.perform(get("/orders/" + order.getId()).header(HEADER, "not valid")).andReturn();

        String id = result.getResponse().getHeader(HEADER);
        assertThat(id).isNotEqualTo("not valid");
        assertThat(CorrelationIds.isValid(id)).isTrue();
    }

    @Test
    void setsTheHeaderOnANotFoundResponse() throws Exception {
        mockMvc.perform(get("/orders/" + UUID.randomUUID()).header(HEADER, "c-api-2"))
            .andExpect(status().isNotFound())
            .andExpect(header().string(HEADER, "c-api-2"));
    }

    @Test
    void setsTheHeaderOnABadRequestResponse() throws Exception {
        mockMvc.perform(get("/orders/abc").header(HEADER, "c-api-3"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HEADER, "c-api-3"));
    }

    @Test
    void setsTheHeaderOnAPostResponse() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12").header(HEADER, "c-api-4"))
            .andExpect(status().isAccepted())
            .andExpect(header().string(HEADER, "c-api-4"));
    }

    @Test
    void postUsesTheIdOfTheFilterForTheCommand() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12").header(HEADER, "c-api-5"));

        assertThat(commandCorrelationId()).isEqualTo("c-api-5");
    }

    @Test
    void postUsesTheGeneratedIdInTheCommandAndTheResponseHeader() throws Exception {
        MvcResult result = mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12")).andReturn();

        assertThat(commandCorrelationId()).isEqualTo(result.getResponse().getHeader(HEADER));
    }

    @Test
    void logLinesOfARequestCarryItsCorrelationId() throws Exception {
        try (LogCapture logs = LogCapture.of("com.ticket.order")) {
            mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12").header(HEADER, "c-log-1"));

            assertThat(logs.mdcValues("correlationId")).contains("c-log-1");
        }
    }

    @Test
    void logLinesOfTwoRequestsCarryTheirOwnIds() throws Exception {
        try (LogCapture logs = LogCapture.of("com.ticket.order")) {
            mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12").header(HEADER, "c-log-1"));
            mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12").header(HEADER, "c-log-2"));

            List<LogCapture.Line> lines = logs.lines();
            assertSoftly(softly -> {
                softly.assertThat(lines).anyMatch(line ->
                    line.message().startsWith("Created order") && "c-log-1".equals(line.correlationId()));
                softly.assertThat(lines).anyMatch(line ->
                    line.message().startsWith("Repeated request for order") && "c-log-2".equals(line.correlationId()));
            });
        }
    }

    @Test
    void removesTheIdFromTheLoggingContextAfterTheRequest() throws Exception {
        mockMvc.perform(create("key-1", "cust-1", "evt-001", "A-12").header(HEADER, "c-api-6"));

        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void printsTheCorrelationIdInTheLogPattern() {
        String pattern = environment.getProperty("logging.pattern.level");

        assertThat(pattern).contains("%X{correlationId");
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void twoRequestsAtTheSameMomentKeepTheirOwnIds(RepetitionInfo repetition) {
        String round = String.valueOf(repetition.getCurrentRepetition());
        Callable<MvcResult> first = () -> mockMvc
            .perform(create("key-a-" + round, "cust-1", "evt-001", "A-12").header(HEADER, "c-a-" + round))
            .andReturn();
        Callable<MvcResult> second = () -> mockMvc
            .perform(create("key-b-" + round, "cust-1", "evt-001", "A-13").header(HEADER, "c-b-" + round))
            .andReturn();

        try (LogCapture logs = LogCapture.of("com.ticket.order")) {
            List<MvcResult> results = ConcurrentRunner.runTogether(List.of(first, second));

            UUID firstId = unchecked(results.get(0));
            UUID secondId = unchecked(results.get(1));
            List<LogCapture.Line> lines = logs.lines();
            assertSoftly(softly -> {
                softly.assertThat(lines).anyMatch(line ->
                    ("Created order " + firstId).equals(line.message()) && ("c-a-" + round).equals(line.correlationId()));
                softly.assertThat(lines).anyMatch(line ->
                    ("Created order " + secondId).equals(line.message()) && ("c-b-" + round).equals(line.correlationId()));
            });
        }
    }

    private OrderResponse read(UUID id) throws Exception {
        MvcResult result = mockMvc.perform(get("/orders/" + id)).andExpect(status().isOk()).andReturn();
        return mapper.readValue(result.getResponse().getContentAsString(), OrderResponse.class);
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

    private String commandCorrelationId() {
        String json = jdbc.sql("SELECT CAST(payload AS text) FROM outbox_event").query(String.class).single();
        MessageEnvelope<?> envelope = codec.fromJson(json);
        return envelope.correlationId();
    }

    private static Order pending() {
        return Order.pending("key-" + UUID.randomUUID(), "cust-1", "evt-001", "A-12");
    }

    private static MockHttpServletRequestBuilder create(String key, String customer, String eventId, String seatId) {
        return post("/orders")
            .header("Idempotency-Key", key)
            .header("X-Customer-Id", customer)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"eventId\":\"" + eventId + "\",\"seatId\":\"" + seatId + "\"}");
    }

    private record Problem(int status, String detail) {
    }
}
