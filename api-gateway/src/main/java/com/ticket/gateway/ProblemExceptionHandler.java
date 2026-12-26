package com.ticket.gateway;

import com.ticket.gateway.ProblemMapping.Problem;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

@Component
@Order(-2)
class ProblemExceptionHandler implements WebExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProblemExceptionHandler.class);
    private static final int SERVER_ERROR = 500;

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        ServerHttpResponse response = exchange.getResponse();
        if (response.isCommitted()) {
            return Mono.error(error);
        }
        Problem problem = ProblemMapping.of(error);
        log(exchange, problem, error);
        byte[] body = ProblemJson
            .of(problem.status(), problem.title(), problem.detail(), exchange.getRequest().getPath().value())
            .getBytes(StandardCharsets.UTF_8);
        response.setStatusCode(HttpStatusCode.valueOf(problem.status()));
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        response.getHeaders().setContentLength(body.length);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    private static void log(ServerWebExchange exchange, Problem problem, Throwable error) {
        if (problem.status() >= SERVER_ERROR) {
            LOGGER.warn("{} {} failed with {}: {}", exchange.getRequest().getMethod(),
                exchange.getRequest().getPath().value(), problem.status(), error.toString());
        } else {
            LOGGER.debug("{} {} failed with {}: {}", exchange.getRequest().getMethod(),
                exchange.getRequest().getPath().value(), problem.status(), error.toString());
        }
    }
}
