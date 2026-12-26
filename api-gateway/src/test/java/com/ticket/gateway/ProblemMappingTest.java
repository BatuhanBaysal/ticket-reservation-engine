package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.gateway.ProblemMapping.Problem;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;
import reactor.netty.http.client.PrematureCloseException;

class ProblemMappingTest {

    private static final String SECRET_MESSAGE = "secret-host.internal:8081 refused";

    @Test
    void aRefusedConnectionIs503() {
        assertThat(ProblemMapping.of(new ConnectException(SECRET_MESSAGE)).status()).isEqualTo(503);
    }

    @Test
    void anUnknownHostIs503() {
        assertThat(ProblemMapping.of(new UnknownHostException(SECRET_MESSAGE)).status()).isEqualTo(503);
    }

    @Test
    void aConnectTimeoutIs504() {
        assertThat(ProblemMapping.of(new ConnectTimeoutException(SECRET_MESSAGE)).status()).isEqualTo(504);
    }

    @Test
    void aReadTimeoutIs504() {
        assertThat(ProblemMapping.of(ReadTimeoutException.INSTANCE).status()).isEqualTo(504);
    }

    @Test
    void aTimeoutExceptionIs504() {
        assertThat(ProblemMapping.of(new TimeoutException(SECRET_MESSAGE)).status()).isEqualTo(504);
    }

    @Test
    void aClosedConnectionIs502() {
        IOException closed = new IOException("Connection prematurely closed before response");
        assertThat(ProblemMapping.of(closed).status()).isEqualTo(502);
    }

    @Test
    void aResetConnectionIs502() {
        assertThat(ProblemMapping.of(new IOException("Connection reset by peer")).status()).isEqualTo(502);
    }

    @Test
    void aMissingRouteIs404() {
        assertThat(ProblemMapping.of(new ResponseStatusException(HttpStatus.NOT_FOUND)).status()).isEqualTo(404);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 405, 415, 503})
    void aResponseStatusKeepsItsStatus(int status) {
        Problem problem = ProblemMapping.of(new ResponseStatusException(HttpStatusCode.valueOf(status)));

        assertThat(problem.status()).isEqualTo(status);
    }

    @Test
    void aNetworkCauseWinsOverAStatusWrapper() {
        ResponseStatusException wrapper = new ResponseStatusException(
            HttpStatus.INTERNAL_SERVER_ERROR, "wrapper", new ConnectException(SECRET_MESSAGE));

        assertThat(ProblemMapping.of(wrapper).status()).isEqualTo(503);
    }

    @Test
    void theCauseChainIsSearched() {
        Throwable error = new RuntimeException(new RuntimeException(new ConnectException(SECRET_MESSAGE)));

        assertThat(ProblemMapping.of(error).status()).isEqualTo(503);
    }

    @Test
    void aTimeoutWinsOverAnotherNetworkErrorInTheChain() {
        Throwable error = new IOException("closed", ReadTimeoutException.INSTANCE);

        assertThat(ProblemMapping.of(error).status()).isEqualTo(504);
    }

    @Test
    void anyOtherExceptionIs500() {
        assertThat(ProblemMapping.of(new IllegalStateException(SECRET_MESSAGE)).status()).isEqualTo(500);
    }

    @Test
    void theDetailNeverContainsTheMessage() {
        List<Throwable> errors = List.of(
            new ConnectException(SECRET_MESSAGE),
            new UnknownHostException(SECRET_MESSAGE),
            new ConnectTimeoutException(SECRET_MESSAGE),
            new TimeoutException(SECRET_MESSAGE),
            new IOException(SECRET_MESSAGE),
            new ResponseStatusException(HttpStatus.NOT_FOUND, SECRET_MESSAGE),
            new IllegalStateException(SECRET_MESSAGE));

        for (Throwable error : errors) {
            Problem problem = ProblemMapping.of(error);
            assertThat(problem.detail() + problem.title()).doesNotContain("secret-host").doesNotContain("8081");
        }
    }

    @Test
    void theTitleIsTheReasonPhrase() {
        assertSoftly(softly -> {
            softly.assertThat(ProblemMapping.of(new ConnectException()).title()).isEqualTo("Service Unavailable");
            softly.assertThat(ProblemMapping.of(new TimeoutException()).title()).isEqualTo("Gateway Timeout");
            softly.assertThat(ProblemMapping.of(new IOException()).title()).isEqualTo("Bad Gateway");
            softly.assertThat(ProblemMapping.of(new IllegalStateException()).title())
                .isEqualTo("Internal Server Error");
        });
    }

    @Test
    void anUnknownStatusHasAGenericTitle() {
        Problem problem = ProblemMapping.of(new ResponseStatusException(HttpStatusCode.valueOf(499)));

        assertThat(problem.title()).isEqualTo("Error");
    }

    @Test
    void theDetailOfA4xxIsGeneric() {
        Problem problem = ProblemMapping.of(new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED));

        assertThat(problem.detail()).isEqualTo("The request could not be handled.");
    }

    @Test
    void theDetailOfA5xxIsGeneric() {
        Problem problem = ProblemMapping.of(new IllegalStateException(SECRET_MESSAGE));

        assertThat(problem.detail()).isEqualTo("The gateway could not handle the request.");
    }
}
