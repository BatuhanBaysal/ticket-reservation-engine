package com.ticket.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationIdFilter implements WebFilter {

    static final String HEADER = "X-Correlation-Id";
    static final String CONTEXT_KEY = "correlationId";

    private static final Logger LOGGER = LoggerFactory.getLogger(CorrelationIdFilter.class);
    private static final int DEFAULT_STATUS = 200;

    CorrelationIdFilter() {
        MdcContextPropagation.register();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String id = CorrelationIds.validOrNew(exchange.getRequest().getHeaders().getFirst(HEADER));
        ServerHttpRequest request = exchange.getRequest().mutate()
            .headers(headers -> headers.set(HEADER, id))
            .build();
        ServerWebExchange forwarded = exchange.mutate().request(request).build();
        long start = System.nanoTime();
        forwarded.getResponse().beforeCommit(() -> {
            forwarded.getResponse().getHeaders().set(HEADER, id);
            logRequest(forwarded, id, start);
            return Mono.empty();
        });
        return chain.filter(forwarded).contextWrite(context -> context.put(CONTEXT_KEY, id));
    }

    private static void logRequest(ServerWebExchange exchange, String id, long start) {
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        long millis = (System.nanoTime() - start) / 1_000_000;
        String previous = MDC.get(CONTEXT_KEY);
        MDC.put(CONTEXT_KEY, id);
        try {
            LOGGER.info("{} {} {} {} ms",
                exchange.getRequest().getMethod(),
                exchange.getRequest().getPath().value(),
                status == null ? DEFAULT_STATUS : status.value(),
                millis);
        } finally {
            if (previous == null) {
                MDC.remove(CONTEXT_KEY);
            } else {
                MDC.put(CONTEXT_KEY, previous);
            }
        }
    }
}
