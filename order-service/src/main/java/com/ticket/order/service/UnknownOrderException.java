package com.ticket.order.service;

import java.io.Serial;
import java.util.UUID;

public final class UnknownOrderException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public UnknownOrderException(UUID orderId) {
        super("Unknown order " + orderId);
    }
}
