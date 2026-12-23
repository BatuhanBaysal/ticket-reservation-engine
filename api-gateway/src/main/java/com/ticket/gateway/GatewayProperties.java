package com.ticket.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(String internalSecret) {

    public GatewayProperties {
        if (internalSecret == null || internalSecret.isBlank()) {
            throw new IllegalArgumentException("gateway.internal-secret must not be blank");
        }
    }
}
