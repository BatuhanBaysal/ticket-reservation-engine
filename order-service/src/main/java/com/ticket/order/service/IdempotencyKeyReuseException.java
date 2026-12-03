package com.ticket.order.service;

import java.io.Serial;

public final class IdempotencyKeyReuseException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public IdempotencyKeyReuseException() {
        super("The Idempotency-Key was already used with another request.");
    }
}
