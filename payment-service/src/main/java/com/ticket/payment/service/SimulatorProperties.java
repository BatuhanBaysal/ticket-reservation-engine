package com.ticket.payment.service;

import com.ticket.events.Require;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "payment.simulator")
public record SimulatorProperties(@DefaultValue("SUCCESS") SimulatorMode mode) {

    public SimulatorProperties {
        Require.notNull(mode, "mode");
    }
}
