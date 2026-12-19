package com.ticket.system;

import java.util.HashMap;
import java.util.Map;

final class SystemStacks {

    private static final Map<Settings, SystemStack> STACKS = new HashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(SystemStacks::closeAll));
    }

    private SystemStacks() {
    }

    static synchronized SystemStack of(Settings settings) {
        SystemStack stack = STACKS.get(settings);
        if (stack == null) {
            stack = SystemStack.start(settings);
            STACKS.put(settings, stack);
        }
        return stack;
    }

    private static synchronized void closeAll() {
        STACKS.values().forEach(SystemStack::close);
        STACKS.clear();
    }
}
