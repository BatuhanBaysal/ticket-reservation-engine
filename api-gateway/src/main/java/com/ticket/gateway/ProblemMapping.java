package com.ticket.gateway;

import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class ProblemMapping {

    private static final int MAX_DEPTH = 10;
    private static final int NOT_FOUND = 404;
    private static final int BAD_GATEWAY = 502;
    private static final int SERVICE_UNAVAILABLE = 503;
    private static final int GATEWAY_TIMEOUT = 504;
    private static final int INTERNAL_SERVER_ERROR = 500;

    private ProblemMapping() {
    }

    static Problem of(Throwable error) {
        Integer network = networkStatus(error);
        if (network != null) {
            return forStatus(network);
        }
        ResponseStatusException statusError = responseStatus(error);
        if (statusError != null) {
            return forStatus(statusError.getStatusCode().value());
        }
        return forStatus(INTERNAL_SERVER_ERROR);
    }

    private static Integer networkStatus(Throwable error) {
        boolean timeout = false;
        boolean unavailable = false;
        boolean closed = false;
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < MAX_DEPTH; depth++) {
            if (cause instanceof ConnectTimeoutException
                || cause instanceof ReadTimeoutException
                || cause instanceof TimeoutException) {
                timeout = true;
            } else if (cause instanceof ConnectException || cause instanceof UnknownHostException) {
                unavailable = true;
            } else if (cause instanceof IOException) {
                closed = true;
            }
            cause = cause.getCause();
        }
        if (timeout) {
            return GATEWAY_TIMEOUT;
        }
        if (unavailable) {
            return SERVICE_UNAVAILABLE;
        }
        return closed ? BAD_GATEWAY : null;
    }

    private static ResponseStatusException responseStatus(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < MAX_DEPTH; depth++) {
            if (cause instanceof ResponseStatusException statusError) {
                return statusError;
            }
            cause = cause.getCause();
        }
        return null;
    }

    private static Problem forStatus(int status) {
        return switch (status) {
            case NOT_FOUND -> new Problem(NOT_FOUND, "Not Found", "No route matches the request.");
            case BAD_GATEWAY -> new Problem(BAD_GATEWAY, "Bad Gateway", "The service could not answer the request.");
            case SERVICE_UNAVAILABLE -> new Problem(SERVICE_UNAVAILABLE, "Service Unavailable",
                "The service is not available. Try again later.");
            case GATEWAY_TIMEOUT -> new Problem(GATEWAY_TIMEOUT, "Gateway Timeout",
                "The service did not answer in time. Try again later.");
            default -> generic(status);
        };
    }

    private static Problem generic(int status) {
        HttpStatus known = HttpStatus.resolve(status);
        String title = known == null ? "Error" : known.getReasonPhrase();
        String detail = status >= INTERNAL_SERVER_ERROR
            ? "The gateway could not handle the request."
            : "The request could not be handled.";
        return new Problem(status, title, detail);
    }

    record Problem(int status, String title, String detail) {
    }
}
