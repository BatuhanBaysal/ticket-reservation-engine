package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ticket.order.controller.CorrelationIdFilter;
import com.ticket.order.controller.CorrelationIds;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OrderApiDocsTest {

    private static final String CORRELATION_HEADER = "X-Correlation-Id";
    private static final String PROBLEM_JSON = "application/problem+json";
    private static final String JSON = "application/json";

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private CorrelationIdFilter filter;

    @Autowired
    private Environment environment;

    private final JsonMapper mapper = JsonMapper.builder().build();

    private MockMvc mockMvc;
    private Node docs;

    @BeforeEach
    void readTheDescription() throws Exception {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
        String body = mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
        docs = new Node(mapper.readValue(body, Map.class));
    }

    @Test
    void servesTheDescriptionAsJson() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
    }

    @Test
    void declaresAnOpenApiVersion() {
        assertThat(docs.at("openapi").text()).startsWith("3.");
    }

    @Test
    void namesTheApi() {
        assertThat(docs.at("info", "title").text()).isEqualTo("order-service API");
    }

    @Test
    void listsExactlyTheTwoPaths() {
        assertThat(docs.at("paths").keys()).containsExactlyInAnyOrder("/orders", "/orders/{id}");
    }

    @Test
    void describesOnlyPostOnOrders() {
        assertThat(docs.at("paths", "/orders").keys()).containsExactly("post");
    }

    @Test
    void describesOnlyGetOnOrdersById() {
        assertThat(docs.at("paths", "/orders/{id}").keys()).containsExactly("get");
    }

    @Test
    void postTakesTheThreeHeaders() {
        Map<String, Node> parameters = parametersOf(post());

        assertSoftly(softly -> {
            softly.assertThat(parameters.keySet())
                .containsExactlyInAnyOrder("Idempotency-Key", "X-Customer-Id", CORRELATION_HEADER);
            softly.assertThat(parameters.values()).allMatch(parameter -> "header".equals(parameter.at("in").text()));
        });
    }

    @Test
    void requiresTheIdempotencyKey() {
        assertThat(parametersOf(post()).get("Idempotency-Key").at("required").text()).isEqualTo("true");
    }

    @Test
    void requiresTheCustomerId() {
        assertThat(parametersOf(post()).get("X-Customer-Id").at("required").text()).isEqualTo("true");
    }

    @Test
    void doesNotRequireTheCorrelationId() {
        assertThat(parametersOf(post()).get(CORRELATION_HEADER).at("required").text()).isNotEqualTo("true");
    }

    @Test
    void limitsTheIdempotencyKeyToSixtyFourCharacters() {
        Node key = parametersOf(post()).get("Idempotency-Key");

        assertThat(key.at("schema", "maxLength").text()).isEqualTo("64");
    }

    @Test
    void describesEveryHeaderOfPost() {
        Map<String, Node> parameters = parametersOf(post());

        assertSoftly(softly -> parameters.forEach((name, parameter) ->
            softly.assertThat(parameter.at("description").text()).as(name).isNotBlank()));
    }

    @Test
    void postBodyUsesTheCreateOrderRequestSchema() {
        Node schema = post().at("requestBody", "content", JSON, "schema", "$ref");

        assertThat(schema.text()).endsWith("/CreateOrderRequest");
    }

    @Test
    void requestSchemaRequiresEventIdAndSeatId() {
        List<String> required = docs.at("components", "schemas", "CreateOrderRequest", "required")
            .items().stream().map(Node::text).toList();

        assertThat(required).containsExactlyInAnyOrder("eventId", "seatId");
    }

    @Test
    void requestSchemaLimitsTheIdsToSixtyFourCharacters() {
        Node properties = docs.at("components", "schemas", "CreateOrderRequest", "properties");

        assertSoftly(softly -> {
            softly.assertThat(properties.at("eventId", "maxLength").text()).isEqualTo("64");
            softly.assertThat(properties.at("seatId", "maxLength").text()).isEqualTo("64");
        });
    }

    @Test
    void postDescribesTheStatusCodes() {
        assertThat(post().at("responses").keys()).containsExactlyInAnyOrder("202", "400", "422");
    }

    @Test
    void acceptedAnswerUsesTheOrderCreatedSchema() {
        Node schema = post().at("responses", "202", "content", JSON, "schema", "$ref");

        assertThat(schema.text()).endsWith("/OrderCreatedResponse");
    }

    @Test
    void acceptedAnswerHasTheLocationHeader() {
        assertThat(post().at("responses", "202", "headers").keys()).contains("Location", CORRELATION_HEADER);
    }

    @Test
    void postErrorsAreProblemDetails() {
        assertSoftly(softly -> Stream.of("400", "422").forEach(code -> {
            Node content = post().at("responses", code, "content");
            softly.assertThat(content.keys()).as(code).contains(PROBLEM_JSON);
            softly.assertThat(content.at(PROBLEM_JSON, "schema", "$ref").text()).as(code).endsWith("/ProblemDetail");
        }));
    }

    @Test
    void getTakesTheIdAsAUuidInThePath() {
        Node id = parametersOf(getOperation()).get("id");

        assertSoftly(softly -> {
            softly.assertThat(id.at("in").text()).isEqualTo("path");
            softly.assertThat(id.at("required").text()).isEqualTo("true");
            softly.assertThat(id.at("schema", "type").text()).isEqualTo("string");
            softly.assertThat(id.at("schema", "format").text()).isEqualTo("uuid");
        });
    }

    @Test
    void getTakesTheOptionalCorrelationIdHeader() {
        Node header = parametersOf(getOperation()).get(CORRELATION_HEADER);

        assertSoftly(softly -> {
            softly.assertThat(header.exists()).isTrue();
            softly.assertThat(header.at("in").text()).isEqualTo("header");
            softly.assertThat(header.at("required").text()).isNotEqualTo("true");
        });
    }

    @Test
    void getDescribesTheStatusCodes() {
        assertThat(getOperation().at("responses").keys()).containsExactlyInAnyOrder("200", "400", "404");
    }

    @Test
    void okAnswerUsesTheOrderResponseSchema() {
        Node schema = getOperation().at("responses", "200", "content", JSON, "schema", "$ref");

        assertThat(schema.text()).endsWith("/OrderResponse");
    }

    @Test
    void getErrorsAreProblemDetails() {
        assertSoftly(softly -> Stream.of("400", "404").forEach(code -> {
            Node content = getOperation().at("responses", code, "content");
            softly.assertThat(content.keys()).as(code).contains(PROBLEM_JSON);
            softly.assertThat(content.at(PROBLEM_JSON, "schema", "$ref").text()).as(code).endsWith("/ProblemDetail");
        }));
    }

    @Test
    void everyResponseHasTheCorrelationIdHeader() {
        assertSoftly(softly -> Stream.of(post(), getOperation()).forEach(operation ->
            operation.at("responses").keys().forEach(code ->
                softly.assertThat(operation.at("responses", code, "headers").keys())
                    .as(code).contains(CORRELATION_HEADER))));
    }

    @Test
    void everyResponseHasADescription() {
        assertSoftly(softly -> Stream.of(post(), getOperation()).forEach(operation ->
            operation.at("responses").keys().forEach(code ->
                softly.assertThat(operation.at("responses", code, "description").text()).as(code).isNotBlank())));
    }

    @Test
    void orderResponseSchemaListsTheSixFields() {
        Node properties = docs.at("components", "schemas", "OrderResponse", "properties");

        assertThat(properties.keys())
            .containsExactlyInAnyOrder("orderId", "status", "cancelReason", "eventId", "seatId", "amount");
    }

    @Test
    void orderResponseStatusListsTheFourStates() {
        List<String> states = docs.at("components", "schemas", "OrderResponse", "properties", "status", "enum")
            .items().stream().map(Node::text).toList();

        assertThat(states).containsExactlyInAnyOrder("PENDING", "AWAITING_PAYMENT", "CONFIRMED", "CANCELLED");
    }

    @Test
    void orderCreatedResponseSchemaHasTheOrderId() {
        Node properties = docs.at("components", "schemas", "OrderCreatedResponse", "properties");

        assertSoftly(softly -> {
            softly.assertThat(properties.keys()).containsExactly("orderId");
            softly.assertThat(properties.at("orderId", "format").text()).isEqualTo("uuid");
        });
    }

    @Test
    void problemDetailSchemaIsDefined() {
        Node properties = docs.at("components", "schemas", "ProblemDetail", "properties");

        assertThat(properties.keys()).contains("status", "title", "detail");
    }

    @Test
    void doesNotServeTheSwaggerUiPage() throws Exception {
        mockMvc.perform(get("/swagger-ui.html")).andExpect(status().isNotFound());
    }

    @Test
    void doesNotServeTheSwaggerUiIndex() throws Exception {
        mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isNotFound());
    }

    @Test
    void theSwaggerUiSettingIsOff() {
        assertThat(environment.getProperty("springdoc.swagger-ui.enabled")).isEqualTo("false");
    }

    @Test
    void theActuatorStaysAtHealth() {
        assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
    }

    @Test
    void doesNotExposeTheInfoEndpoint() throws Exception {
        mockMvc.perform(get("/actuator/info")).andExpect(status().isNotFound());
    }

    @Test
    void theDescriptionCarriesACorrelationIdHeader() throws Exception {
        MvcResult result = mockMvc.perform(get("/v3/api-docs")).andReturn();

        assertThat(CorrelationIds.isValid(result.getResponse().getHeader(CORRELATION_HEADER))).isTrue();
    }

    private Node post() {
        return docs.at("paths", "/orders", "post");
    }

    private Node getOperation() {
        return docs.at("paths", "/orders/{id}", "get");
    }

    private static Map<String, Node> parametersOf(Node operation) {
        return operation.at("parameters").items().stream()
            .collect(Collectors.toMap(parameter -> parameter.at("name").text(), parameter -> parameter));
    }

    private record Node(Object value) {

        Node at(String... path) {
            Object current = value;
            for (String key : path) {
                current = current instanceof Map<?, ?> map ? map.get(key) : null;
            }
            return new Node(current);
        }

        boolean exists() {
            return value != null;
        }

        Set<String> keys() {
            return value instanceof Map<?, ?> map
                ? map.keySet().stream().map(String::valueOf).collect(Collectors.toSet())
                : Set.of();
        }

        List<Node> items() {
            return value instanceof List<?> list ? list.stream().map(Node::new).toList() : List.of();
        }

        String text() {
            return value == null ? null : String.valueOf(value);
        }
    }
}
