package com.ticket.order.service;

import com.ticket.events.Require;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "order.payment-retry")
public record PaymentRetryProperties(
    @DefaultValue("true") boolean enabled,
    @DefaultValue("5s") Duration interval,
    @DefaultValue("30s") Duration timeout) {

    public PaymentRetryProperties {
        requirePositive(interval, "interval");
        requirePositive(timeout, "timeout");
    }

    private static void requirePositive(Duration value, String name) {
        Require.notNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }
}
