package com.ticket.gateway;

import io.micrometer.context.ContextRegistry;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.MDC;

final class MdcContextPropagation {

    private static final AtomicBoolean REGISTERED = new AtomicBoolean();

    private MdcContextPropagation() {
    }

    static void register() {
        if (REGISTERED.compareAndSet(false, true)) {
            ContextRegistry.getInstance().registerThreadLocalAccessor(
                CorrelationIdFilter.CONTEXT_KEY,
                () -> MDC.get(CorrelationIdFilter.CONTEXT_KEY),
                value -> MDC.put(CorrelationIdFilter.CONTEXT_KEY, value),
                () -> MDC.remove(CorrelationIdFilter.CONTEXT_KEY));
        }
    }
}
