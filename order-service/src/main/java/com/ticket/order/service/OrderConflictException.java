package com.ticket.order.service;

import java.io.Serial;

public final class OrderConflictException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public OrderConflictException(int attempts, Throwable cause) {
        super("The order was changed concurrently in all " + attempts + " attempts", cause);
    }
}
