package com.ticket.order.controller;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "order.security")
public record InternalSecretProperties(@DefaultValue("") String internalSecret) {

    public InternalSecretProperties {
        internalSecret = internalSecret == null ? "" : internalSecret;
    }
}
