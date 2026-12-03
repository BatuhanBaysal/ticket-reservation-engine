package com.ticket.order.controller;

import java.util.UUID;

public final class CorrelationIds {

    private static final int MAX_LENGTH = 64;
    private static final int FIRST_VISIBLE = 0x21;
    private static final int LAST_VISIBLE = 0x7E;

    private CorrelationIds() {
    }

    public static String resolve(String header) {
        return isValid(header) ? header : UUID.randomUUID().toString();
    }

    public static boolean isValid(String value) {
        return value != null
            && !value.isEmpty()
            && value.length() <= MAX_LENGTH
            && value.chars().allMatch(character -> character >= FIRST_VISIBLE && character <= LAST_VISIBLE);
    }
}
