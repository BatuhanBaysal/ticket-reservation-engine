package com.ticket.gateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "gateway.timeouts")
public record TimeoutProperties(
    @DefaultValue("2s") Duration connect,
    @DefaultValue("10s") Duration response) {

    public TimeoutProperties {
        requirePositive(connect, "connect");
        requirePositive(response, "response");
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }
}
