package com.ticket.gateway;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

final class WarningThrottle {

    private static final long NEVER = Long.MIN_VALUE;

    private final long intervalNanos;
    private final AtomicLong last = new AtomicLong(NEVER);

    WarningThrottle(Duration interval) {
        this.intervalNanos = interval.toNanos();
    }

    boolean shouldWarn(long nowNanos) {
        while (true) {
            long previous = last.get();
            if (previous != NEVER && nowNanos - previous < intervalNanos) {
                return false;
            }
            if (last.compareAndSet(previous, nowNanos)) {
                return true;
            }
        }
    }
}
