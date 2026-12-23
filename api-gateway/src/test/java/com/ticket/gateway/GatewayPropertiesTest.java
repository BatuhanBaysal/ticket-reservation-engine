package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class GatewayPropertiesTest {

    @Test
    void bindsTheConfiguredSecret() {
        GatewayProperties properties = bind(Map.of("gateway.internal-secret", "s3cret"));

        assertThat(properties.internalSecret()).isEqualTo("s3cret");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void rejectsABlankSecret(String secret) {
        assertThatThrownBy(() -> new GatewayProperties(secret))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("gateway.internal-secret must not be blank");
    }

    @Test
    void failsToBindWithoutASecret() {
        assertThatThrownBy(() -> bind(Map.of())).isInstanceOf(BindException.class);
    }

    @Test
    void theStartFailsWithoutASecret() {
        runner().run(context -> assertThat(context).hasFailed());
    }

    @Test
    void theStartWorksWithASecret() {
        runner().withPropertyValues("gateway.internal-secret=s3cret")
            .run(context -> assertThat(context).hasNotFailed());
    }

    private static GatewayProperties bind(Map<String, String> values) {
        Binder binder = new Binder(new MapConfigurationPropertySource(values));
        return binder.bindOrCreate("gateway", GatewayProperties.class);
    }

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayProperties.class)
    static class PropertiesConfiguration {
    }
}
