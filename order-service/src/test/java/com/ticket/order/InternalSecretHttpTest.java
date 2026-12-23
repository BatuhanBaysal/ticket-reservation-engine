package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "order.security.internal-secret=integration-secret")
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class InternalSecretHttpTest {

    private static final String SECRET = "integration-secret";
    private static final String HEADER = "X-Internal-Secret";
    private static final String BODY = "{\"eventId\":\"evt-secret\",\"seatId\":\"A-1\"}";

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private JdbcClient jdbc;

    @Test
    void withoutTheSecretTheAnswerIs401() {
        HttpResponse<String> response = get("/orders/" + UUID.randomUUID(), null);

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void withAWrongSecretTheAnswerIs401() {
        HttpResponse<String> response = get("/orders/" + UUID.randomUUID(), "wrong-secret");

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void withTheRightSecretTheAnswerIsTheNormalOne() {
        HttpResponse<String> response = get("/orders/" + UUID.randomUUID(), SECRET);

        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    void aPostWithTheSecretIsAccepted() {
        HttpResponse<String> response = post(UUID.randomUUID().toString(), SECRET);

        assertSoftly(softly -> {
            softly.assertThat(response.statusCode()).isEqualTo(202);
            softly.assertThat(response.headers().firstValue("Location").orElse("")).startsWith("/orders/");
        });
    }

    @Test
    void aPostWithoutTheSecretCreatesNoOrder() {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> response = post(key, null);

        Long orders = jdbc.sql("SELECT count(*) FROM orders WHERE idempotency_key = :key")
            .param("key", key)
            .query(Long.class)
            .single();
        assertSoftly(softly -> {
            softly.assertThat(response.statusCode()).isEqualTo(401);
            softly.assertThat(orders).isZero();
        });
    }

    @Test
    void healthStaysOpen() {
        HttpResponse<String> response = get("/actuator/health", null);

        assertSoftly(softly -> {
            softly.assertThat(response.statusCode()).isEqualTo(200);
            softly.assertThat(response.body()).contains("\"status\":\"UP\"");
        });
    }

    @Test
    void theUnauthorizedAnswerIsAProblemJson() {
        HttpResponse<String> response = get("/orders/" + UUID.randomUUID(), null);

        assertSoftly(softly -> {
            softly.assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .startsWith("application/problem+json");
            softly.assertThat(response.body()).contains("\"status\":401").contains("\"title\":\"Unauthorized\"");
        });
    }

    @Test
    void theUnauthorizedAnswerCarriesTheCorrelationId() {
        HttpRequest request = request("/orders/" + UUID.randomUUID(), null)
            .header("X-Correlation-Id", "client-id-401")
            .GET()
            .build();

        HttpResponse<String> response = send(request);

        assertThat(response.headers().firstValue("X-Correlation-Id")).contains("client-id-401");
    }

    @Test
    void anotherActuatorPathNeedsTheSecret() {
        HttpResponse<String> response = get("/actuator/info", null);

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void aPathThatClimbsOutOfTheHealthPathIsNotLetThrough() {
        HttpResponse<String> response = get("/actuator/health/../../orders/" + UUID.randomUUID(), null);

        assertThat(response.statusCode()).isIn(400, 401);
    }

    @Test
    void theOpenApiDescriptionNeedsTheSecret() {
        HttpResponse<String> response = get("/v3/api-docs", null);

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void theOpenApiDescriptionIsServedWithTheSecret() {
        HttpResponse<String> response = get("/v3/api-docs", SECRET);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> get(String path, String secret) {
        return send(request(path, secret).GET().build());
    }

    private HttpResponse<String> post(String key, String secret) {
        HttpRequest.Builder builder = request("/orders", secret)
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", key)
            .header("X-Customer-Id", "customer-secret")
            .POST(HttpRequest.BodyPublishers.ofString(BODY));
        return send(builder.build());
    }

    private HttpRequest.Builder request(String path, String secret) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (secret != null) {
            builder.header(HEADER, secret);
        }
        return builder;
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("The request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the answer", e);
        }
    }
}
