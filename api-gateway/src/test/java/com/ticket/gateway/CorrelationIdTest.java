package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;

class CorrelationIdTest extends GatewayTest {

    private static final String HEADER = "X-Correlation-Id";

    static Stream<String> invalidIds() {
        return Stream.of("x".repeat(65), "has space", "a b c");
    }

    @Test
    void generatesAnIdForTheDownstreamRequestWhenTheHeaderIsMissing() {
        answerOf("/api/orders/1", null);

        assertThat(UUID.fromString(STUB.last().header(HEADER))).isNotNull();
    }

    @Test
    void returnsTheGeneratedIdInTheAnswer() {
        HttpHeaders answer = answerOf("/api/orders/1", null);

        assertThat(answer.getFirst(HEADER)).isEqualTo(STUB.last().header(HEADER));
    }

    @Test
    void keepsAValidIdOfTheClient() {
        HttpHeaders answer = answerOf("/api/orders/1", "order-7f3a91");

        assertSoftly(softly -> {
            softly.assertThat(STUB.last().header(HEADER)).isEqualTo("order-7f3a91");
            softly.assertThat(answer.getFirst(HEADER)).isEqualTo("order-7f3a91");
        });
    }

    @Test
    void acceptsAnIdOfExactlySixtyFourCharacters() {
        String id = "a".repeat(64);

        HttpHeaders answer = answerOf("/api/orders/1", id);

        assertThat(answer.getFirst(HEADER)).isEqualTo(id);
    }

    @ParameterizedTest
    @MethodSource("invalidIds")
    void replacesAnInvalidId(String id) {
        HttpHeaders answer = answerOf("/api/orders/1", id);

        String downstream = STUB.last().header(HEADER);
        assertSoftly(softly -> {
            softly.assertThat(downstream).isNotEqualTo(id);
            softly.assertThat(CorrelationIds.isValid(downstream)).isTrue();
            softly.assertThat(answer.getFirst(HEADER)).isEqualTo(downstream);
        });
    }

    @Test
    void givesTwoRequestsTwoDifferentIds() {
        String first = answerOf("/api/orders/1", null).getFirst(HEADER);
        String second = answerOf("/api/orders/1", null).getFirst(HEADER);

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void addsTheIdToTheAnswerOfAPathWithoutARoute() {
        HttpHeaders answer = answerOf("/unknown", null);

        assertThat(CorrelationIds.isValid(answer.getFirst(HEADER))).isTrue();
    }

    @Test
    void addsTheIdToTheAnswerOfTheHealthEndpoint() {
        HttpHeaders answer = answerOf("/actuator/health", "health-check-1");

        assertThat(answer.getFirst(HEADER)).isEqualTo("health-check-1");
    }

    @Test
    void answersWithOneIdWhenTheDownstreamAnswerHasOne() {
        STUB.reply(200, Map.of(HEADER, "from-stub"), "");

        HttpHeaders answer = answerOf("/api/orders/1", null);

        assertSoftly(softly -> {
            softly.assertThat(answer.getValuesAsList(HEADER)).hasSize(1);
            softly.assertThat(answer.getFirst(HEADER)).isEqualTo(STUB.last().header(HEADER));
        });
    }

    @Test
    void forwardsOneValueWhenTheClientSendsTwo() {
        client.get().uri("/api/orders/1").header(HEADER, "first-id", "second-id").exchange()
            .expectStatus().isOk();

        assertThat(STUB.last().headers().get("x-correlation-id")).containsExactly("first-id");
    }

    private HttpHeaders answerOf(String path, String id) {
        WebTestClient.RequestHeadersSpec<?> request = client.get().uri(path);
        if (id != null) {
            request = request.header(HEADER, id);
        }
        return request.exchange().expectBody().returnResult().getResponseHeaders();
    }
}
