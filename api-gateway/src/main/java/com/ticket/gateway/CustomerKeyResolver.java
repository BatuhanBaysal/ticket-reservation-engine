package com.ticket.gateway;

import java.net.InetSocketAddress;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component("customerKeyResolver")
class CustomerKeyResolver implements KeyResolver {

    static final String HEADER = "X-Customer-Id";
    static final int MAX_CUSTOMER_ID_LENGTH = 64;

    private final RateLimitProperties properties;

    CustomerKeyResolver(RateLimitProperties properties) {
        this.properties = properties;
    }

    @Override
    public Mono<String> resolve(ServerWebExchange exchange) {
        if (!properties.enabled()) {
            return Mono.empty();
        }
        String customer = exchange.getRequest().getHeaders().getFirst(HEADER);
        if (customer != null) {
            String trimmed = customer.trim();
            if (!trimmed.isEmpty() && trimmed.length() <= MAX_CUSTOMER_ID_LENGTH) {
                return Mono.just("customer:" + trimmed);
            }
        }
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return Mono.empty();
        }
        return Mono.just("address:" + remote.getAddress().getHostAddress());
    }
}
