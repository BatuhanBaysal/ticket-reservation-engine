package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EnvironmentNamesTest {

    @ParameterizedTest
    @CsvSource({
        "payment.simulator.mode,PAYMENT_SIMULATOR_MODE",
        "order.payment-retry.timeout,ORDER_PAYMENTRETRY_TIMEOUT",
        "inventory.hold.duration,INVENTORY_HOLD_DURATION",
        "inventory.hold.expiry.interval,INVENTORY_HOLD_EXPIRY_INTERVAL"
    })
    void turnsAPropertyIntoAnEnvironmentVariable(String property, String variable) {
        assertThat(EnvironmentNames.of(property)).isEqualTo(variable);
    }

    @Test
    void rejectsABlankProperty() {
        assertThatThrownBy(() -> EnvironmentNames.of(" "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("property must not be blank");
    }

    @Test
    void rejectsAMissingProperty() {
        assertThatThrownBy(() -> EnvironmentNames.of(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("property must not be blank");
    }

    @ParameterizedTest
    @CsvSource({
        "gateway.rate-limit.burst-capacity,GATEWAY_RATE_LIMIT_BURST_CAPACITY",
        "order.payment-retry.timeout,ORDER_PAYMENT_RETRY_TIMEOUT",
        "payment.simulator.mode,PAYMENT_SIMULATOR_MODE"
    })
    void turnsAPropertyIntoThePlaceholderForm(String property, String variable) {
        assertThat(EnvironmentNames.placeholderForm(property)).isEqualTo(variable);
    }

    @Test
    void rejectsABlankPropertyForThePlaceholderForm() {
        assertThatThrownBy(() -> EnvironmentNames.placeholderForm(" "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("property must not be blank");
    }
}
