package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class TimeoutPropertiesTest {

    @Test
    void waitsTwoSecondsForTheConnectionAndTenForTheAnswerByDefault() {
        TimeoutProperties properties = bind(Map.of());

        assertThat(properties).isEqualTo(new TimeoutProperties(Duration.ofSeconds(2), Duration.ofSeconds(10)));
    }

    @Test
    void bindsTheConfiguredValues() {
        Map<String, String> values = Map.of(
            "gateway.timeouts.connect", "500ms",
            "gateway.timeouts.response", "3s");

        TimeoutProperties properties = bind(values);

        assertThat(properties).isEqualTo(new TimeoutProperties(Duration.ofMillis(500), Duration.ofSeconds(3)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void rejectsAConnectTimeoutOfZeroOrLess(String value) {
        Duration connect = Duration.parse(value);

        assertThatThrownBy(() -> new TimeoutProperties(connect, Duration.ofSeconds(10)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("connect must be positive");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void rejectsAResponseTimeoutOfZeroOrLess(String value) {
        Duration response = Duration.parse(value);

        assertThatThrownBy(() -> new TimeoutProperties(Duration.ofSeconds(2), response))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("response must be positive");
    }

    private static TimeoutProperties bind(Map<String, String> values) {
        Binder binder = new Binder(new MapConfigurationPropertySource(values));
        return binder.bindOrCreate("gateway.timeouts", TimeoutProperties.class);
    }
}
