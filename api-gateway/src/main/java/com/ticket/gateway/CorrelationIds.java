package com.ticket.gateway;

import java.util.UUID;

final class CorrelationIds {

    static final int MAX_LENGTH = 64;

    private static final char FIRST_VISIBLE = 0x21;
    private static final char LAST_VISIBLE = 0x7E;

    private CorrelationIds() {
    }

    static boolean isValid(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_LENGTH) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < FIRST_VISIBLE || character > LAST_VISIBLE) {
                return false;
            }
        }
        return true;
    }

    static String generate() {
        return UUID.randomUUID().toString();
    }

    static String validOrNew(String value) {
        return isValid(value) ? value : generate();
    }
}
