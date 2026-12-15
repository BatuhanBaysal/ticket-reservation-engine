package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class PaymentRetryPropertiesTest {

    @Test
    void runsEveryFiveSecondsWithAThirtySecondTimeoutByDefault() {
        PaymentRetryProperties properties = bind(Map.of());

        assertThat(properties)
            .isEqualTo(new PaymentRetryProperties(true, Duration.ofSeconds(5), Duration.ofSeconds(30)));
    }

    @Test
    void bindsTheConfiguredValues() {
        Map<String, String> values = Map.of(
            "order.payment-retry.enabled", "false",
            "order.payment-retry.interval", "1s",
            "order.payment-retry.timeout", "3s");

        PaymentRetryProperties properties = bind(values);

        assertThat(properties)
            .isEqualTo(new PaymentRetryProperties(false, Duration.ofSeconds(1), Duration.ofSeconds(3)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void rejectsAnIntervalOfZeroOrLess(String value) {
        Duration interval = Duration.parse(value);

        assertThatThrownBy(() -> new PaymentRetryProperties(true, interval, Duration.ofSeconds(30)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("interval must be positive");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void rejectsATimeoutOfZeroOrLess(String value) {
        Duration timeout = Duration.parse(value);

        assertThatThrownBy(() -> new PaymentRetryProperties(true, Duration.ofSeconds(5), timeout))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("timeout must be positive");
    }

    @Test
    void rejectsAMissingInterval() {
        assertThatThrownBy(() -> new PaymentRetryProperties(true, null, Duration.ofSeconds(30)))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("interval");
    }

    @Test
    void rejectsAMissingTimeout() {
        assertThatThrownBy(() -> new PaymentRetryProperties(true, Duration.ofSeconds(5), null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("timeout");
    }

    private static PaymentRetryProperties bind(Map<String, String> values) {
        Binder binder = new Binder(new MapConfigurationPropertySource(values));
        return binder.bindOrCreate("order.payment-retry", PaymentRetryProperties.class);
    }
}
