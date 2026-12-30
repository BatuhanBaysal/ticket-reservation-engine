package com.ticket.system;

import java.util.Locale;

final class EnvironmentNames {

    private EnvironmentNames() {
    }

    static String of(String property) {
        requireProperty(property);
        return property.replace(".", "_").replace("-", "").toUpperCase(Locale.ROOT);
    }

    static String placeholderForm(String property) {
        requireProperty(property);
        return property.replace(".", "_").replace("-", "_").toUpperCase(Locale.ROOT);
    }

    private static void requireProperty(String property) {
        if (property == null || property.isBlank()) {
            throw new IllegalArgumentException("property must not be blank");
        }
    }
}
