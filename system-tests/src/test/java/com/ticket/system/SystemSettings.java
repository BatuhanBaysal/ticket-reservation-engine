package com.ticket.system;

final class SystemSettings {

    private SystemSettings() {
    }

    static Settings fast() {
        return Settings.defaults()
            .with(Service.ORDER, "order.payment-retry.timeout", "8s")
            .with(Service.ORDER, "order.payment-retry.interval", "1s");
    }
}
