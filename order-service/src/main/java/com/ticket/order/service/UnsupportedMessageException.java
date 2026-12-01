package com.ticket.order.service;

import java.io.Serial;

public final class UnsupportedMessageException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public UnsupportedMessageException(String type) {
        super("order-service does not handle messages of type " + type);
    }
}
