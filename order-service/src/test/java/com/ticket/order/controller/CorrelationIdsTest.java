package com.ticket.order.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class CorrelationIdsTest {

    @Test
    void returnsAValidHeaderAsItIs() {
        String id = CorrelationIds.resolve("c-7f3a91");

        assertThat(id).isEqualTo("c-7f3a91");
    }

    @Test
    void acceptsTheLongestValidHeader() {
        String header = "a".repeat(64);

        assertThat(CorrelationIds.resolve(header)).isEqualTo(header);
    }

    @Test
    void acceptsVisibleAsciiSymbols() {
        String id = CorrelationIds.resolve("a.b_c:1/2-x");

        assertThat(id).isEqualTo("a.b_c:1/2-x");
    }

    @Test
    void createsAnIdWhenTheHeaderIsMissing() {
        String id = CorrelationIds.resolve(null);

        assertThat(UUID.fromString(id)).isNotNull();
    }

    @Test
    void createsAnIdWhenTheHeaderIsEmpty() {
        String id = CorrelationIds.resolve("");

        assertThat(CorrelationIds.isValid(id)).isTrue();
    }

    @Test
    void createsAnIdWhenTheHeaderIsTooLong() {
        String header = "a".repeat(65);

        assertThat(CorrelationIds.resolve(header)).isNotEqualTo(header);
    }

    @Test
    void createsAnIdWhenTheHeaderHasASpace() {
        assertThat(CorrelationIds.resolve("not valid")).isNotEqualTo("not valid");
    }

    @Test
    void createsAnIdWhenTheHeaderHasANonAsciiCharacter() {
        assertThat(CorrelationIds.resolve("çok")).isNotEqualTo("çok");
    }

    @Test
    void createsAnIdWhenTheHeaderHasAControlCharacter() {
        assertThat(CorrelationIds.resolve("a\tb")).isNotEqualTo("a\tb");
    }

    @Test
    void createsADifferentIdEachTime() {
        assertThat(CorrelationIds.resolve(null)).isNotEqualTo(CorrelationIds.resolve(null));
    }
}
