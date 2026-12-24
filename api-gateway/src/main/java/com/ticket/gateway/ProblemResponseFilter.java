package com.ticket.gateway;

import java.nio.charset.StandardCharsets;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class ProblemResponseFilter implements WebFilter {

    static final String REMAINING_HEADER = "X-RateLimit-Remaining";

    private static final int TOO_MANY_REQUESTS = 429;
    private static final String DETAIL = "The request limit of the customer is reached. Try again later.";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpResponse response = new ProblemResponse(exchange.getResponse(), exchange.getRequest().getPath().value());
        return chain.filter(exchange.mutate().response(response).build());
    }

    private static final class ProblemResponse extends ServerHttpResponseDecorator {

        private final String path;

        ProblemResponse(ServerHttpResponse delegate, String path) {
            super(delegate);
            this.path = path;
        }

        @Override
        public Mono<Void> setComplete() {
            if (!isRateLimited()) {
                return super.setComplete();
            }
            byte[] body = ProblemJson.of(TOO_MANY_REQUESTS, "Too Many Requests", DETAIL, path)
                .getBytes(StandardCharsets.UTF_8);
            getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
            getHeaders().setContentLength(body.length);
            return writeWith(Mono.just(bufferFactory().wrap(body)));
        }

        private boolean isRateLimited() {
            HttpStatusCode status = getStatusCode();
            return !isCommitted()
                && status != null
                && status.value() == TOO_MANY_REQUESTS
                && getHeaders().containsHeader(REMAINING_HEADER);
        }
    }
}
