package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.gateway.BrokenDownstream.Mode;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"gateway.timeouts.connect=3s", "gateway.timeouts.response=1s"})
@ActiveProfiles("test")
class DownstreamErrorTest {

    private static final String HEADER = "X-Correlation-Id";
    private static final BrokenDownstream DOWNSTREAM = new BrokenDownstream();
    private static final List<String> INTERNAL = List.of(
        "127.0.0.1", "localhost", "Exception", "netty", "reactor", "refused", "Connection", "java.", "at com.");

    @Value("${local.server.port}")
    private int port;

    private WebTestClient client;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("gateway.routes.order.uri", DOWNSTREAM::uri);
        registry.add("gateway.internal-secret", () -> "test-secret");
    }

    @AfterAll
    static void stop() {
        DOWNSTREAM.close();
    }

    @BeforeEach
    void connect() {
        client = WebTestClient.bindToServer()
            .baseUrl("http://127.0.0.1:" + port)
            .responseTimeout(Duration.ofSeconds(30))
            .build();
    }

    @Test
    void answers503WhenTheDownstreamRefusesTheConnection() {
        assertThat(call(Mode.REFUSE, null).status()).isEqualTo(503);
    }

    @Test
    void the503BodyIsInTheProblemFormat() {
        assertProblem(call(Mode.REFUSE, null), 503, "Service Unavailable");
    }

    @Test
    void the503BodyHasNoInternalDetails() {
        assertNoInternalDetails(call(Mode.REFUSE, null).body());
    }

    @Test
    void the503AnswerHasTheCorrelationId() {
        Answer answer = call(Mode.REFUSE, null);

        assertThat(CorrelationIds.isValid(answer.headers().getFirst(HEADER))).isTrue();
    }

    @Test
    void answers504WhenTheResponseIsSlow() {
        Answer answer = call(Mode.SILENT, null);

        assertSoftly(softly -> {
            softly.assertThat(answer.status()).isEqualTo(504);
            softly.assertThat(answer.millis()).isBetween(800L, 8000L);
        });
    }

    @Test
    void the504BodyIsInTheProblemFormat() {
        assertProblem(call(Mode.SILENT, null), 504, "Gateway Timeout");
    }

    @Test
    void the504BodyHasNoInternalDetails() {
        assertNoInternalDetails(call(Mode.SILENT, null).body());
    }

    @Test
    void the504AnswerHasTheCorrelationId() {
        Answer answer = call(Mode.SILENT, null);

        assertThat(CorrelationIds.isValid(answer.headers().getFirst(HEADER))).isTrue();
    }

    @Test
    void answers502WhenTheDownstreamClosesTheConnection() {
        assertThat(call(Mode.DROP, null).status()).isEqualTo(502);
    }

    @Test
    void the502BodyIsInTheProblemFormat() {
        assertProblem(call(Mode.DROP, null), 502, "Bad Gateway");
    }

    @Test
    void the502BodyHasNoInternalDetails() {
        assertNoInternalDetails(call(Mode.DROP, null).body());
    }

    @Test
    void the502AnswerHasTheCorrelationId() {
        Answer answer = call(Mode.DROP, null);

        assertThat(CorrelationIds.isValid(answer.headers().getFirst(HEADER))).isTrue();
    }

    @Test
    void aCorrelationIdOfTheClientIsKeptInAnErrorAnswer() {
        Answer answer = call(Mode.REFUSE, "error-id-1");

        assertThat(answer.headers().getFirst(HEADER)).isEqualTo("error-id-1");
    }

    @Test
    void theLogLineShowsTheErrorStatus() {
        try (LogCapture logs = LogCapture.of("com.ticket.gateway")) {
            call(Mode.REFUSE, null);

            assertThat(logs.startingWith("GET /api/orders/1 503 ")).hasSize(1);
        }
    }

    @Test
    void theGatewayStaysUpAfterAnError() {
        call(Mode.SILENT, null);

        client.get().uri("/actuator/health").exchange().expectStatus().isOk();
    }

    @Test
    void healthIsNotAffectedByTheDownstream() {
        DOWNSTREAM.use(Mode.REFUSE);

        String body = client.get().uri("/actuator/health").exchange().expectStatus().isOk()
            .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).contains("\"status\":\"UP\"");
    }

    private Answer call(Mode mode, String correlationId) {
        DOWNSTREAM.use(mode);
        WebTestClient.RequestHeadersSpec<?> request = client.get().uri("/api/orders/1");
        if (correlationId != null) {
            request = request.header(HEADER, correlationId);
        }
        long start = System.nanoTime();
        var result = request.exchange().expectBody(String.class).returnResult();
        long millis = (System.nanoTime() - start) / 1_000_000;
        return new Answer(result.getStatus().value(), result.getResponseHeaders(), result.getResponseBody(), millis);
    }

    private static void assertProblem(Answer answer, int status, String title) {
        assertSoftly(softly -> {
            softly.assertThat(answer.headers().getContentType().toString()).startsWith("application/problem+json");
            softly.assertThat(answer.body()).contains("\"type\":\"about:blank\"");
            softly.assertThat(answer.body()).contains("\"title\":\"" + title + "\"");
            softly.assertThat(answer.body()).contains("\"status\":" + status);
            softly.assertThat(answer.body()).contains("\"detail\":");
            softly.assertThat(answer.body()).contains("\"instance\":\"/api/orders/1\"");
        });
    }

    private static void assertNoInternalDetails(String body) {
        assertThat(body).isNotBlank();
        for (String internal : INTERNAL) {
            assertThat(body).as("the body has " + internal).doesNotContain(internal);
        }
        assertThat(body).doesNotContain(String.valueOf(DOWNSTREAM.port()));
    }

    private record Answer(int status, HttpHeaders headers, String body, long millis) {
    }
}
