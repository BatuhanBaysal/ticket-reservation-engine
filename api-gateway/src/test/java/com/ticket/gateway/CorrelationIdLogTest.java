package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

class CorrelationIdLogTest extends GatewayTest {

    private static final String HEADER = "X-Correlation-Id";
    private static final String LOGGER = "com.ticket.gateway";

    @Value("${logging.pattern.level}")
    private String pattern;

    @Test
    void writesOneLogLineForARequest() {
        try (LogCapture logs = LogCapture.of(LOGGER)) {
            client.get().uri("/actuator/health").exchange().expectStatus().isOk();

            assertThat(logs.startingWith("GET /actuator/health")).hasSize(1);
        }
    }

    @Test
    void theLogLineCarriesTheIdInTheLoggingContext() {
        try (LogCapture logs = LogCapture.of(LOGGER)) {
            String id = client.get().uri("/actuator/health").exchange().expectStatus().isOk()
                .expectBody().returnResult().getResponseHeaders().getFirst(HEADER);

            ILoggingEvent event = logs.startingWith("GET /actuator/health").get(0);
            assertThat(event.getMDCPropertyMap()).containsEntry("correlationId", id);
        }
    }

    @Test
    void theLogLineCarriesAnIdOfTheClient() {
        try (LogCapture logs = LogCapture.of(LOGGER)) {
            client.get().uri("/actuator/health").header(HEADER, "client-id-1").exchange().expectStatus().isOk();

            ILoggingEvent event = logs.startingWith("GET /actuator/health").get(0);
            assertThat(event.getMDCPropertyMap()).containsEntry("correlationId", "client-id-1");
        }
    }

    @Test
    void theLogLineShowsMethodPathAndStatus() {
        STUB.reply(200, Map.of(), "");
        try (LogCapture logs = LogCapture.of(LOGGER)) {
            client.get().uri("/api/orders/42").exchange().expectStatus().isOk();

            assertThat(logs.startingWith("GET /api/orders/42").get(0).getFormattedMessage())
                .startsWith("GET /api/orders/42 200 ");
        }
    }

    @Test
    void theLogLineShowsTheDuration() {
        try (LogCapture logs = LogCapture.of(LOGGER)) {
            client.get().uri("/actuator/health").exchange().expectStatus().isOk();

            assertThat(logs.startingWith("GET /actuator/health").get(0).getFormattedMessage())
                .matches("GET /actuator/health 200 \\d+ ms");
        }
    }

    @Test
    void theLogLineOfAPathWithoutARouteShows404() {
        try (LogCapture logs = LogCapture.of(LOGGER)) {
            client.get().uri("/unknown").exchange().expectStatus().isNotFound();

            assertThat(logs.startingWith("GET /unknown").get(0).getFormattedMessage())
                .startsWith("GET /unknown 404 ");
        }
    }

    @Test
    void theLogLineOfADownstreamErrorShowsItsStatus() {
        STUB.reply(500, Map.of(), "");
        try (LogCapture logs = LogCapture.of(LOGGER)) {
            client.get().uri("/api/orders/7").exchange().expectStatus().is5xxServerError();

            assertSoftly(softly -> {
                softly.assertThat(logs.startingWith("GET /api/orders/7")).hasSize(1);
                softly.assertThat(logs.startingWith("GET /api/orders/7").get(0).getFormattedMessage())
                    .startsWith("GET /api/orders/7 500 ");
            });
        }
    }

    @Test
    void theLogPatternPrintsTheId() {
        assertThat(pattern).contains("%X{correlationId");
    }
}
