package com.ticket.order.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "order.payment-retry.enabled", havingValue = "true", matchIfMissing = true)
class PaymentRetryJob implements SchedulingConfigurer {

    private final PaymentRetry retry;
    private final PaymentRetryProperties properties;

    PaymentRetryJob(PaymentRetry retry, PaymentRetryProperties properties) {
        this.retry = retry;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(this::run, properties.interval());
    }

    void run() {
        retry.retryOverdueOrders();
        retry.cancelUnresolvedOrders();
    }
}
