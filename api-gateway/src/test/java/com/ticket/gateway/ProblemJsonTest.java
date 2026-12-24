package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ProblemJsonTest {

    @Test
    void writesTheFieldsOfTheErrorFormat() {
        String json = ProblemJson.of(429, "Too Many Requests", "Try again later.", "/api/orders");

        assertThat(json).isEqualTo("{\"type\":\"about:blank\",\"title\":\"Too Many Requests\","
            + "\"status\":429,\"detail\":\"Try again later.\",\"instance\":\"/api/orders\"}");
    }

    @Test
    void escapesAQuote() {
        assertThat(ProblemJson.of(400, "t", "d", "/a\"b")).contains("\"instance\":\"/a\\\"b\"");
    }

    @Test
    void escapesABackslash() {
        assertThat(ProblemJson.of(400, "t", "d", "/a\\b")).contains("\"instance\":\"/a\\\\b\"");
    }

    @Test
    void escapesLineBreaksAndTabs() {
        assertThat(ProblemJson.of(400, "t", "a\nb\rc\td", "/x")).contains("\"detail\":\"a\\nb\\rc\\td\"");
    }

    @Test
    void escapesAControlCharacter() {
        assertThat(ProblemJson.of(400, "t", "a\u0001b", "/x")).contains("\"detail\":\"a\\u0001b\"");
    }
}
