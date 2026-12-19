package com.ticket.system;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SettingsTest {

    @Test
    void hasNoOverridesByDefault() {
        Settings settings = Settings.defaults();

        for (Service service : Service.values()) {
            assertThat(settings.of(service)).isEmpty();
        }
    }

    @Test
    void addsAnOverrideForOneService() {
        Settings settings = Settings.defaults().with(Service.PAYMENT, "payment.simulator.mode", "DECLINE");

        assertThat(settings.of(Service.PAYMENT)).containsEntry("payment.simulator.mode", "DECLINE");
    }

    @Test
    void leavesTheOtherServicesAlone() {
        Settings settings = Settings.defaults().with(Service.PAYMENT, "payment.simulator.mode", "DECLINE");

        assertThat(settings.of(Service.ORDER)).isEmpty();
        assertThat(settings.of(Service.INVENTORY)).isEmpty();
    }

    @Test
    void doesNotChangeTheOriginal() {
        Settings original = Settings.defaults();

        original.with(Service.ORDER, "order.payment-retry.timeout", "3s");

        assertThat(original.of(Service.ORDER)).isEmpty();
    }

    @Test
    void twoSettingsWithTheSameOverridesAreEqual() {
        Settings first = Settings.defaults().with(Service.ORDER, "order.payment-retry.timeout", "3s");
        Settings second = Settings.defaults().with(Service.ORDER, "order.payment-retry.timeout", "3s");

        assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
    }

    @Test
    void replacesAnOverrideOfTheSameProperty() {
        Settings settings = Settings.defaults()
            .with(Service.PAYMENT, "payment.simulator.mode", "DECLINE")
            .with(Service.PAYMENT, "payment.simulator.mode", "NO_REPLY");

        assertThat(settings.of(Service.PAYMENT)).containsExactly(
            org.assertj.core.api.Assertions.entry("payment.simulator.mode", "NO_REPLY"));
    }
}
