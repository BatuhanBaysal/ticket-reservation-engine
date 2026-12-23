package com.ticket.order.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class InternalSecretFilterTest {

    private static final String SECRET = "secret-value";
    private static final String HEADER = "X-Internal-Secret";

    private final InternalSecretFilter filter = new InternalSecretFilter(new InternalSecretProperties(SECRET));
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain chain = new MockFilterChain();

    @Test
    void passesARequestWithTheRightSecret() throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, SECRET);

        filter.doFilter(request, response, chain);

        assertSoftly(softly -> {
            softly.assertThat(chain.getRequest()).isNotNull();
            softly.assertThat(response.getStatus()).isEqualTo(200);
        });
    }

    @Test
    void answers401WithoutTheSecret() throws Exception {
        filter.doFilter(request("GET", "/orders/1"), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void answers401WithAWrongSecret() throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, "wrong-value");

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"secret-valu", "secret-value-and-more"})
    void answers401WithASecretOfAnotherLength(String given) throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, given);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void answers401WithAnEmptyHeader() throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, "");

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void doesNotCallTheChainWhenItRejects() throws Exception {
        filter.doFilter(request("POST", "/orders"), response, chain);

        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void answersWithTheProblemMediaType() throws Exception {
        filter.doFilter(request("GET", "/orders/1"), response, chain);

        assertThat(response.getContentType()).isEqualTo("application/problem+json");
    }

    @Test
    void writesTheProblemBody() throws Exception {
        filter.doFilter(request("GET", "/orders/1"), response, chain);

        String body = body();
        assertSoftly(softly -> {
            softly.assertThat(body).contains("\"type\":\"about:blank\"");
            softly.assertThat(body).contains("\"title\":\"Unauthorized\"");
            softly.assertThat(body).contains("\"status\":401");
            softly.assertThat(body).contains("\"detail\":\"A valid internal secret is required.\"");
            softly.assertThat(body).contains("\"instance\":\"/orders/1\"");
        });
    }

    @Test
    void doesNotEchoTheGivenSecret() throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, "given-wrong-secret");

        filter.doFilter(request, response, chain);

        assertThat(body()).doesNotContain("given-wrong-secret").doesNotContain(SECRET);
    }

    @Test
    void letsTheHealthPathThrough() throws Exception {
        filter.doFilter(request("GET", "/actuator/health"), response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void requiresTheSecretOnAHealthSubPath() throws Exception {
        filter.doFilter(request("GET", "/actuator/health/liveness"), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void requiresTheSecretOnAnotherActuatorPath() throws Exception {
        filter.doFilter(request("GET", "/actuator/info"), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void requiresTheSecretOnTheOrdersPath() throws Exception {
        filter.doFilter(request("POST", "/orders"), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void usesTheServletPathNotTheRawUri() throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.setRequestURI("/actuator/health/../../orders/1");

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void isOffWhenTheSettingIsEmpty() throws Exception {
        InternalSecretFilter off = new InternalSecretFilter(new InternalSecretProperties(""));

        off.doFilter(request("GET", "/orders/1"), response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void isOffWhenTheSettingIsBlank() throws Exception {
        InternalSecretFilter off = new InternalSecretFilter(new InternalSecretProperties("   "));

        off.doFilter(request("GET", "/orders/1"), response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void passesAWrongHeaderWhenTheCheckIsOff() throws Exception {
        InternalSecretFilter off = new InternalSecretFilter(new InternalSecretProperties(""));
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, "anything");

        off.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void acceptsASecretWithSpecialCharacters() throws Exception {
        InternalSecretFilter special = new InternalSecretFilter(new InternalSecretProperties("p@ss:w0rd/+=;"));
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, "p@ss:w0rd/+=;");

        special.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void acceptsASecretWithNonAsciiCharacters() throws Exception {
        InternalSecretFilter special = new InternalSecretFilter(new InternalSecretProperties("\u015fifre"));
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, "\u015fifre");

        special.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void answers401WithTheSecretInAnotherCase() throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader(HEADER, SECRET.toUpperCase());

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void ignoresTheCaseOfTheHeaderName() throws Exception {
        MockHttpServletRequest request = request("GET", "/orders/1");
        request.addHeader("x-internal-secret", SECRET);

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    private String body() throws UnsupportedEncodingException {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return request;
    }
}
