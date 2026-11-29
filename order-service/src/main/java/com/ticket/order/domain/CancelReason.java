package com.ticket.order.domain;

public enum CancelReason {
    SEAT_UNAVAILABLE,
    PAYMENT_DECLINED,
    PAYMENT_UNRESOLVED,
    HOLD_EXPIRED,
    SEAT_LOST
}
