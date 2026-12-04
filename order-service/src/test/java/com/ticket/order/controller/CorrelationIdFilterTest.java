package com.ticket.order.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorrelationIdFilterTest {

    private static final String HEADER = "X-Correlation-Id";

    private final CorrelationIdFilter filter = new CorrelationIdFilter();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/orders/1");
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void returnsAValidHeaderAsItIs() throws Exception {
        request.addHeader(HEADER, "c-7f3a91");

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(response.getHeader(HEADER)).isEqualTo("c-7f3a91");
    }

    @Test
    void createsAnIdWhenTheHeaderIsMissing() throws Exception {
        filter.doFilter(request, response, (req, res) -> { });

        assertThat(UUID.fromString(response.getHeader(HEADER))).isNotNull();
    }

    @Test
    void createsAnIdWhenTheHeaderIsInvalid() throws Exception {
        request.addHeader(HEADER, "not valid");

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(response.getHeader(HEADER)).isNotEqualTo("not valid");
        assertThat(CorrelationIds.isValid(response.getHeader(HEADER))).isTrue();
    }

    @Test
    void createsAnIdWhenTheHeaderIsTooLong() throws Exception {
        String tooLong = "a".repeat(65);
        request.addHeader(HEADER, tooLong);

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(response.getHeader(HEADER)).isNotEqualTo(tooLong);
    }

    @Test
    void createsAnIdWhenTheHeaderIsEmpty() throws Exception {
        request.addHeader(HEADER, "");

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(CorrelationIds.isValid(response.getHeader(HEADER))).isTrue();
    }

    @Test
    void putsTheIdInTheLoggingContextDuringTheRequest() throws Exception {
        request.addHeader(HEADER, "c-7f3a91");
        AtomicReference<String> seen = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> seen.set(MDC.get("correlationId")));

        assertThat(seen.get()).isEqualTo("c-7f3a91");
    }

    @Test
    void removesTheIdAfterTheRequest() throws Exception {
        request.addHeader(HEADER, "c-7f3a91");

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void removesTheIdWhenTheChainThrows() {
        request.addHeader(HEADER, "c-7f3a91");
        FilterChain failing = (req, res) -> {
            throw new ServletException("boom");
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, failing))
            .isInstanceOf(ServletException.class);
        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void publishesTheIdAsARequestAttribute() throws Exception {
        request.addHeader(HEADER, "c-7f3a91");

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(request.getAttribute(CorrelationIdFilter.ATTRIBUTE)).isEqualTo("c-7f3a91");
    }

    @Test
    void setsTheResponseHeaderBeforeTheChainRuns() throws Exception {
        request.addHeader(HEADER, "c-7f3a91");
        AtomicReference<String> inside = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> inside.set(response.getHeader(HEADER)));

        assertThat(inside.get()).isEqualTo("c-7f3a91");
    }

    @Test
    void callsTheChainOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        filter.doFilter(request, response, (req, res) -> calls.incrementAndGet());

        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void usesADifferentIdForEachRequestWithoutAHeader() throws Exception {
        MockHttpServletResponse otherResponse = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> { });
        filter.doFilter(new MockHttpServletRequest("GET", "/orders/2"), otherResponse, (req, res) -> { });

        assertThat(response.getHeader(HEADER)).isNotEqualTo(otherResponse.getHeader(HEADER));
    }

    @Test
    void runsBeforeEveryOtherFilter() {
        Order order = CorrelationIdFilter.class.getAnnotation(Order.class);

        assertThat(order.value()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }
}
