package com.ticket.gateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "gateway.rate-limit")
public record RateLimitProperties(
    @DefaultValue("true") boolean enabled,
    @DefaultValue("5") int replenishRate,
    @DefaultValue("10") int burstCapacity,
    @DefaultValue("30s") Duration warningInterval) {

    public RateLimitProperties {
        if (replenishRate <= 0) {
            throw new IllegalArgumentException("replenishRate must be positive");
        }
        if (burstCapacity <= 0) {
            throw new IllegalArgumentException("burstCapacity must be positive");
        }
        if (burstCapacity < replenishRate) {
            throw new IllegalArgumentException("burstCapacity must not be less than replenishRate");
        }
        if (warningInterval == null || warningInterval.isZero() || warningInterval.isNegative()) {
            throw new IllegalArgumentException("warningInterval must be positive");
        }
    }
}
