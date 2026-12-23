package com.ticket.order.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class InternalSecretFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Internal-Secret";

    private static final Logger LOGGER = LoggerFactory.getLogger(InternalSecretFilter.class);
    private static final String HEALTH_PATH = "/actuator/health";
    private static final String DETAIL = "A valid internal secret is required.";

    private final boolean enabled;
    private final byte[] expected;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public InternalSecretFilter(InternalSecretProperties properties) {
        this.enabled = !properties.internalSecret().isBlank();
        this.expected = enabled ? digest(properties.internalSecret()) : new byte[0];
        if (!enabled) {
            LOGGER.warn("The internal secret is not set: order-service accepts every request");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !enabled || HEALTH_PATH.equals(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String given = getHeaderIgnoreCase(request, HEADER);
        if (given != null && MessageDigest.isEqual(digest(given), expected)) {
            chain.doFilter(request, response);
            return;
        }
        LOGGER.warn("Rejected {} {}: the internal secret is missing or wrong",
            request.getMethod(), request.getRequestURI());
        reject(request, response);
    }

    private static String getHeaderIgnoreCase(HttpServletRequest request, String targetName) {
        String value = request.getHeader(targetName);
        if (value != null) {
            return value;
        }
        Enumeration<String> names = request.getHeaderNames();
        if (names == null) {
            return null;
        }
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (name.equalsIgnoreCase(targetName)) {
                return request.getHeader(name);
            }
        }
        return null;
    }

    private void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Problem problem = new Problem("about:blank", "Unauthorized", HttpServletResponse.SC_UNAUTHORIZED,
            DETAIL, request.getRequestURI());
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getOutputStream().write(mapper.writeValueAsBytes(problem));
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    record Problem(String type, String title, int status, String detail, String instance) {
    }
}
