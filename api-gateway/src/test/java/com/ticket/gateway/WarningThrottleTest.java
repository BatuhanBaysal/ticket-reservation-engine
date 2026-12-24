package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class WarningThrottleTest {

    private static final long SECOND = Duration.ofSeconds(1).toNanos();

    private final WarningThrottle throttle = new WarningThrottle(Duration.ofSeconds(30));

    @Test
    void warnsTheFirstTime() {
        assertThat(throttle.shouldWarn(0)).isTrue();
    }

    @Test
    void doesNotWarnAgainWithinTheInterval() {
        throttle.shouldWarn(0);

        assertThat(throttle.shouldWarn(29 * SECOND)).isFalse();
    }

    @Test
    void warnsAgainExactlyAtTheEndOfTheInterval() {
        throttle.shouldWarn(0);

        assertThat(throttle.shouldWarn(30 * SECOND)).isTrue();
    }

    @Test
    void countsTheNextIntervalFromTheLastWarning() {
        throttle.shouldWarn(0);
        throttle.shouldWarn(30 * SECOND);

        assertThat(throttle.shouldWarn(59 * SECOND)).isFalse();
    }
}
