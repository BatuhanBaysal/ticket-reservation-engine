package com.ticket.system;

final class SimulatorModes {

    private static final String PROPERTY = "payment.simulator.mode";
    private static final String VARIABLE = "PAYMENT_SIMULATOR_MODE";
    private static final String DEFAULT_MODE = "SUCCESS";

    private SimulatorModes() {
    }

    static void use(SystemStack stack, String mode) {
        String current = stack.environmentOf(Service.PAYMENT).getOrDefault(VARIABLE, DEFAULT_MODE);
        if (!current.equals(mode)) {
            stack.restart(Service.PAYMENT, PROPERTY, mode);
        }
    }
}
