package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.order.controller.CorrelationIds;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class CorrelationIdFilterHttpTest {

    private static final String HEADER = "X-Correlation-Id";

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MessageCodec codec;

    @BeforeEach
    void emptyTheTables() {
        jdbc.sql("DELETE FROM outbox_event").update();
        jdbc.sql("DELETE FROM orders").update();
    }

    @Test
    void theServerAnswersWithTheCorrelationIdOfTheRequest() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/orders/" + UUID.randomUUID()))
            .header(HEADER, "c-http-1")
            .GET()
            .build();

        HttpResponse<String> response = send(request);

        assertSoftly(softly -> {
            softly.assertThat(response.statusCode()).isEqualTo(404);
            softly.assertThat(response.headers().firstValue(HEADER)).contains("c-http-1");
        });
    }

    @Test
    void theServerCreatesACorrelationIdWhenTheHeaderIsMissing() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/orders/" + UUID.randomUUID())).GET().build();

        HttpResponse<String> response = send(request);

        String id = response.headers().firstValue(HEADER).orElse(null);
        assertThat(CorrelationIds.isValid(id)).isTrue();
    }

    @Test
    void postThroughTheServerUsesTheIdInTheCommand() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/orders"))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", "key-http-1")
            .header("X-Customer-Id", "cust-1")
            .header(HEADER, "c-http-3")
            .POST(HttpRequest.BodyPublishers.ofString("{\"eventId\":\"evt-001\",\"seatId\":\"A-12\"}"))
            .build();

        HttpResponse<String> response = send(request);

        String json = jdbc.sql("SELECT CAST(payload AS text) FROM outbox_event").query(String.class).single();
        MessageEnvelope<?> command = codec.fromJson(json);
        assertSoftly(softly -> {
            softly.assertThat(response.statusCode()).isEqualTo(202);
            softly.assertThat(response.headers().firstValue(HEADER)).contains("c-http-3");
            softly.assertThat(command.correlationId()).isEqualTo("c-http-3");
        });
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + environment.getProperty("local.server.port") + path);
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
