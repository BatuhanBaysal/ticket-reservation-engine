package com.ticket.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class FailOpenWarningFilter implements WebFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(FailOpenWarningFilter.class);
    private static final String UNAVAILABLE = "-1";

    private final WarningThrottle throttle;

    FailOpenWarningFilter(RateLimitProperties properties) {
        this.throttle = new WarningThrottle(properties.warningInterval());
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        exchange.getResponse().beforeCommit(() -> {
            String remaining = exchange.getResponse().getHeaders().getFirst(ProblemResponseFilter.REMAINING_HEADER);
            if (UNAVAILABLE.equals(remaining) && throttle.shouldWarn(System.nanoTime())) {
                LOGGER.warn("The rate limit is not applied: the rate limiter could not reach Redis");
            }
            return Mono.empty();
        });
        return chain.filter(exchange);
    }
}
