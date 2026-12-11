package com.ticket.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class SimulatorPropertiesTest {

    @Test
    void chargesAndRepliesByDefault() {
        SimulatorProperties properties = bind(Map.of());

        assertThat(properties.mode()).isEqualTo(SimulatorMode.SUCCESS);
    }

    @ParameterizedTest
    @EnumSource(SimulatorMode.class)
    void bindsEachMode(SimulatorMode mode) {
        SimulatorProperties properties = bind(Map.of("payment.simulator.mode", mode.name()));

        assertThat(properties.mode()).isEqualTo(mode);
    }

    @Test
    void rejectsAnInvalidModeWhenBinding() {
        assertThatThrownBy(() -> bind(Map.of("payment.simulator.mode", "CHAOS")))
            .isInstanceOf(BindException.class);
    }

    @Test
    void rejectsAMissingMode() {
        assertThatThrownBy(() -> new SimulatorProperties(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("mode");
    }

    @Test
    void anInvalidModeStopsTheStart() {
        new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class)
            .withPropertyValues("payment.simulator.mode=CHAOS")
            .run(context -> assertThat(context).hasFailed());
    }

    private static SimulatorProperties bind(Map<String, String> values) {
        Binder binder = new Binder(new MapConfigurationPropertySource(values));
        return binder.bindOrCreate("payment.simulator", SimulatorProperties.class);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SimulatorProperties.class)
    static class PropertiesConfiguration {
    }
}
