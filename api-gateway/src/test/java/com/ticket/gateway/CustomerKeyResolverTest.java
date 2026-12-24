package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class CustomerKeyResolverTest {

    private static final String HEADER = "X-Customer-Id";

    private final CustomerKeyResolver resolver = new CustomerKeyResolver(properties(true));

    @Test
    void usesTheCustomerId() {
        assertThat(resolve(resolver, "customer-1")).isEqualTo("customer:customer-1");
    }

    @Test
    void trimsTheCustomerId() {
        assertThat(resolve(resolver, "  customer-1 ")).isEqualTo("customer:customer-1");
    }

    @Test
    void acceptsAnIdOfSixtyFourCharacters() {
        String id = "a".repeat(64);

        assertThat(resolve(resolver, id)).isEqualTo("customer:" + id);
    }

    @Test
    void usesTheAddressWithoutTheHeader() {
        assertThat(resolve(resolver, null)).isEqualTo("address:10.0.0.7");
    }

    @Test
    void usesTheAddressForABlankHeader() {
        assertThat(resolve(resolver, "   ")).isEqualTo("address:10.0.0.7");
    }

    @Test
    void usesTheAddressForAnIdLongerThanSixtyFourCharacters() {
        assertThat(resolve(resolver, "a".repeat(65))).isEqualTo("address:10.0.0.7");
    }

    @Test
    void returnsNoKeyWhenTheLimitIsOff() {
        CustomerKeyResolver off = new CustomerKeyResolver(properties(false));

        assertThat(resolve(off, "customer-1")).isNull();
    }

    @Test
    void returnsNoKeyWithoutAnAddress() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders/1").build());

        assertThat(resolver.resolve(exchange).block()).isNull();
    }

    @Test
    void keepsACustomerKeyApartFromAnAddressKey() {
        assertThat(resolve(resolver, "10.0.0.7")).isNotEqualTo(resolve(resolver, null));
    }

    private static String resolve(CustomerKeyResolver resolver, String customer) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("/api/orders/1")
            .remoteAddress(new InetSocketAddress("10.0.0.7", 5000));
        if (customer != null) {
            request.header(HEADER, customer);
        }
        return resolver.resolve(MockServerWebExchange.from(request.build())).block();
    }

    private static RateLimitProperties properties(boolean enabled) {
        return new RateLimitProperties(enabled, 5, 10, Duration.ofSeconds(30));
    }
}
