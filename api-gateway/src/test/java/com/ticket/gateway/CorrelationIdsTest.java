package com.ticket.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class CorrelationIdsTest {

    static Stream<String> validIds() {
        return Stream.of("a", "order-7f3a91", "a".repeat(64), "!~", UUID.randomUUID().toString());
    }

    static Stream<String> invalidIds() {
        return Stream.of("", " ", "a b", "x".repeat(65), "tab\there", "\u00fcnicode", "del\u007F");
    }

    @ParameterizedTest
    @MethodSource("validIds")
    void acceptsAValidId(String id) {
        assertThat(CorrelationIds.isValid(id)).isTrue();
    }

    @ParameterizedTest
    @MethodSource("invalidIds")
    void rejectsAnInvalidId(String id) {
        assertThat(CorrelationIds.isValid(id)).isFalse();
    }

    @Test
    void rejectsAMissingId() {
        assertThat(CorrelationIds.isValid(null)).isFalse();
    }

    @Test
    void generatesAValidId() {
        assertThat(CorrelationIds.isValid(CorrelationIds.generate())).isTrue();
    }

    @Test
    void generatesADifferentIdEachTime() {
        assertThat(CorrelationIds.generate()).isNotEqualTo(CorrelationIds.generate());
    }

    @Test
    void validOrNewKeepsAValidId() {
        assertThat(CorrelationIds.validOrNew("order-7f3a91")).isEqualTo("order-7f3a91");
    }

    @Test
    void validOrNewReplacesAnInvalidId() {
        assertThat(CorrelationIds.validOrNew("a b")).isNotEqualTo("a b").matches(CorrelationIds::isValid);
    }
}
