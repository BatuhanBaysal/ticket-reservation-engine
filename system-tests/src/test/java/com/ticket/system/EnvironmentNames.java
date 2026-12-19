package com.ticket.system;

import java.util.Locale;

final class EnvironmentNames {

    private EnvironmentNames() {
    }

    static String of(String property) {
        if (property == null || property.isBlank()) {
            throw new IllegalArgumentException("property must not be blank");
        }
        return property.replace(".", "_").replace("-", "").toUpperCase(Locale.ROOT);
    }
}
