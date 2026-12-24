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

class RateLimitPropertiesTest {

    @Test
    void limitsToFiveARequestWithABurstOfTenByDefault() {
        RateLimitProperties properties = bind(Map.of());

        assertThat(properties).isEqualTo(new RateLimitProperties(true, 5, 10, Duration.ofSeconds(30)));
    }

    @Test
    void bindsTheConfiguredValues() {
        Map<String, String> values = Map.of(
            "gateway.rate-limit.enabled", "false",
            "gateway.rate-limit.replenish-rate", "2",
            "gateway.rate-limit.burst-capacity", "4",
            "gateway.rate-limit.warning-interval", "5s");

        RateLimitProperties properties = bind(values);

        assertThat(properties).isEqualTo(new RateLimitProperties(false, 2, 4, Duration.ofSeconds(5)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void rejectsAReplenishRateOfZeroOrLess(int rate) {
        assertThatThrownBy(() -> new RateLimitProperties(true, rate, 10, Duration.ofSeconds(30)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("replenishRate must be positive");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void rejectsABurstCapacityOfZeroOrLess(int capacity) {
        assertThatThrownBy(() -> new RateLimitProperties(true, 1, capacity, Duration.ofSeconds(30)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("burstCapacity must be positive");
    }

    @Test
    void rejectsABurstCapacityBelowTheReplenishRate() {
        assertThatThrownBy(() -> new RateLimitProperties(true, 5, 4, Duration.ofSeconds(30)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("burstCapacity must not be less than replenishRate");
    }

    @Test
    void acceptsABurstCapacityEqualToTheReplenishRate() {
        assertThat(new RateLimitProperties(true, 5, 5, Duration.ofSeconds(30)).burstCapacity()).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void rejectsAWarningIntervalOfZeroOrLess(String value) {
        Duration interval = Duration.parse(value);

        assertThatThrownBy(() -> new RateLimitProperties(true, 5, 10, interval))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("warningInterval must be positive");
    }

    private static RateLimitProperties bind(Map<String, String> values) {
        Binder binder = new Binder(new MapConfigurationPropertySource(values));
        return binder.bindOrCreate("gateway.rate-limit", RateLimitProperties.class);
    }
}
