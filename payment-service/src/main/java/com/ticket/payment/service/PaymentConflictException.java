package com.ticket.payment.service;

import java.io.Serial;

public final class PaymentConflictException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public PaymentConflictException(int attempts, Throwable cause) {
        super("The request conflicted with another transaction in all " + attempts + " attempts", cause);
    }
}
