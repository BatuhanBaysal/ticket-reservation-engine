package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

class PaymentRetryJobTest {

    private final PaymentRetry retry = mock(PaymentRetry.class);
    private final PaymentRetryProperties properties =
        new PaymentRetryProperties(true, Duration.ofSeconds(5), Duration.ofSeconds(30));
    private final PaymentRetryJob job = new PaymentRetryJob(retry, properties);

    @Test
    void retriesTheOverdueOrdersWhenItRuns() {
        job.run();

        verify(retry).retryOverdueOrders();
    }

    @Test
    void cancelsTheUnresolvedOrdersWhenItRuns() {
        job.run();

        verify(retry).cancelUnresolvedOrders();
    }

    @Test
    void registersAFixedDelayTaskWithTheConfiguredInterval() {
        ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();

        job.configureTasks(registrar);

        assertThat(registrar.getFixedDelayTaskList()).singleElement()
            .satisfies(task -> assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofSeconds(5)));
    }

    @Test
    void isCreatedByDefault() {
        runner().run(context -> assertThat(context).hasSingleBean(PaymentRetryJob.class));
    }

    @Test
    void isNotCreatedWhenTheSettingIsFalse() {
        runner().withPropertyValues("order.payment-retry.enabled=false")
            .run(context -> assertThat(context).doesNotHaveBean(PaymentRetryJob.class));
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
            .withUserConfiguration(PaymentRetryJob.class)
            .withBean(PaymentRetry.class, () -> mock(PaymentRetry.class))
            .withBean(PaymentRetryProperties.class, () -> properties);
    }
}
