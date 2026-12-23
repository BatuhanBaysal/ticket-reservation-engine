package com.ticket.order.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class InternalSecretPropertiesTest {

    @Test
    void isEmptyByDefault() {
        InternalSecretProperties properties = bind(Map.of());

        assertThat(properties.internalSecret()).isEmpty();
    }

    @Test
    void bindsTheConfiguredSecret() {
        InternalSecretProperties properties = bind(Map.of("order.security.internal-secret", "s3cret"));

        assertThat(properties.internalSecret()).isEqualTo("s3cret");
    }

    @Test
    void turnsAMissingSecretIntoAnEmptyOne() {
        assertThat(new InternalSecretProperties(null).internalSecret()).isEmpty();
    }

    private static InternalSecretProperties bind(Map<String, String> values) {
        Binder binder = new Binder(new MapConfigurationPropertySource(values));
        return binder.bindOrCreate("order.security", InternalSecretProperties.class);
    }
}
