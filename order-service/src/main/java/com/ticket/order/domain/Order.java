package com.ticket.order.domain;

import com.ticket.events.Require;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "orders")
public class Order {

    public static final int MAX_PAYMENT_ATTEMPTS = 3;

    @Id
    private UUID id;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private String idempotencyKey;

    @Column(name = "customer_id", nullable = false, updatable = false)
    private String customerId;

    @Column(name = "event_id", nullable = false, updatable = false)
    private String eventId;

    @Column(name = "seat_id", nullable = false, updatable = false)
    private String seatId;

    @Column(precision = 19, scale = 4)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "cancel_reason")
    private CancelReason cancelReason;

    @Column(name = "payment_deadline")
    private Instant paymentDeadline;

    @Column(name = "payment_attempts", nullable = false)
    private int paymentAttempts;

    @Column(name = "payment_completed_at")
    private Instant paymentCompletedAt;

    @Version
    private Long version;

    protected Order() {
    }

    private Order(String idempotencyKey, String customerId, String eventId, String seatId) {
        this.id = UUID.randomUUID();
        this.idempotencyKey = Require.notBlank(idempotencyKey, "idempotencyKey");
        this.customerId = Require.notBlank(customerId, "customerId");
        this.eventId = Require.notBlank(eventId, "eventId");
        this.seatId = Require.notBlank(seatId, "seatId");
        this.status = OrderStatus.PENDING;
    }

    public static Order pending(String idempotencyKey, String customerId, String eventId, String seatId) {
        return new Order(idempotencyKey, customerId, eventId, seatId);
    }

    public void awaitPayment(BigDecimal paymentAmount, Instant deadline) {
        if (status != OrderStatus.PENDING) {
            throw new IllegalStateException("Only a pending order can await payment, but the order is " + status);
        }
        BigDecimal validAmount = Require.positive(paymentAmount, "amount");
        Instant validDeadline = Require.notNull(deadline, "paymentDeadline");
        this.amount = validAmount;
        this.paymentDeadline = validDeadline;
        this.paymentAttempts = 1;
        this.status = OrderStatus.AWAITING_PAYMENT;
    }

    public void markPaymentCompleted(Instant completedAt) {
        if (status != OrderStatus.AWAITING_PAYMENT) {
            throw new IllegalStateException(
                "Only an order that awaits payment can record a completed payment, but the order is " + status);
        }
        Instant validTime = Require.notNull(completedAt, "paymentCompletedAt");
        if (paymentCompletedAt == null) {
            this.paymentCompletedAt = validTime;
        }
    }

    public void retryPayment(Instant newDeadline) {
        if (status != OrderStatus.AWAITING_PAYMENT) {
            throw new IllegalStateException(
                "Only an order that awaits payment can retry the payment, but the order is " + status);
        }
        if (isPaymentCompleted()) {
            throw new IllegalStateException("The payment of this order completed already");
        }
        if (paymentAttempts >= MAX_PAYMENT_ATTEMPTS) {
            throw new IllegalStateException("The payment was tried " + MAX_PAYMENT_ATTEMPTS + " times already");
        }
        Instant validDeadline = Require.notNull(newDeadline, "paymentDeadline");
        this.paymentDeadline = validDeadline;
        this.paymentAttempts = paymentAttempts + 1;
    }

    public void confirm() {
        if (status != OrderStatus.AWAITING_PAYMENT) {
            throw new IllegalStateException(
                "Only an order that awaits payment can be confirmed, but the order is " + status);
        }
        this.status = OrderStatus.CONFIRMED;
    }

    public void cancel(CancelReason reason) {
        if (status != OrderStatus.PENDING && status != OrderStatus.AWAITING_PAYMENT) {
            throw new IllegalStateException(
                "Only a pending order or an order that awaits payment can be cancelled, but the order is " + status);
        }
        this.cancelReason = Require.notNull(reason, "reason");
        this.status = OrderStatus.CANCELLED;
    }

    public boolean isPaymentCompleted() {
        return paymentCompletedAt != null;
    }

    public UUID getId() {
        return id;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getCustomerId() {
        return customerId;
    }

    public String getEventId() {
        return eventId;
    }

    public String getSeatId() {
        return seatId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public CancelReason getCancelReason() {
        return cancelReason;
    }

    public Instant getPaymentDeadline() {
        return paymentDeadline;
    }

    public int getPaymentAttempts() {
        return paymentAttempts;
    }

    public Instant getPaymentCompletedAt() {
        return paymentCompletedAt;
    }

    public Long getVersion() {
        return version;
    }
}
