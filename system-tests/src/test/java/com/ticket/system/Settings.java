package com.ticket.system;

import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

record Settings(Map<Service, Map<String, String>> overrides) {

    Settings {
        EnumMap<Service, Map<String, String>> copy = new EnumMap<>(Service.class);
        for (Service service : Service.values()) {
            copy.put(service, Map.copyOf(overrides.getOrDefault(service, Map.of())));
        }
        overrides = Collections.unmodifiableMap(copy);
    }

    static Settings defaults() {
        return new Settings(Map.of());
    }

    Settings with(Service service, String property, String value) {
        EnumMap<Service, Map<String, String>> next = new EnumMap<>(Service.class);
        next.putAll(overrides);
        Map<String, String> own = new HashMap<>(overrides.get(service));
        own.put(property, value);
        next.put(service, own);
        return new Settings(next);
    }

    Map<String, String> of(Service service) {
        return overrides.get(service);
    }
}
