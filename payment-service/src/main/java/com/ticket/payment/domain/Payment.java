package com.ticket.payment.domain;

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
@Table(name = "payment")
public class Payment {

    @Id
    private UUID id;

    @Column(name = "payment_request_id", nullable = false, updatable = false)
    private UUID paymentRequestId;

    @Column(name = "order_id", nullable = false, updatable = false)
    private UUID orderId;

    @Column(precision = 19, scale = 4, updatable = false)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    protected Payment() {
    }

    private Payment(UUID paymentRequestId, UUID orderId, BigDecimal amount, PaymentStatus status, Instant now) {
        this.id = UUID.randomUUID();
        this.paymentRequestId = Require.notNull(paymentRequestId, "paymentRequestId");
        this.orderId = Require.notNull(orderId, "orderId");
        this.amount = amount;
        this.status = status;
        Instant created = Require.notNull(now, "now");
        this.createdAt = created;
        this.updatedAt = created;
    }

    public static Payment charged(UUID paymentRequestId, UUID orderId, BigDecimal amount, Instant now) {
        return new Payment(paymentRequestId, orderId, Require.positive(amount, "amount"), PaymentStatus.CHARGED, now);
    }

    public static Payment declined(UUID paymentRequestId, UUID orderId, BigDecimal amount, Instant now) {
        return new Payment(paymentRequestId, orderId, Require.positive(amount, "amount"), PaymentStatus.DECLINED, now);
    }

    public static Payment cancelled(UUID paymentRequestId, UUID orderId, Instant now) {
        return new Payment(paymentRequestId, orderId, null, PaymentStatus.CANCELLED, now);
    }

    public void refund(Instant now) {
        if (status != PaymentStatus.CHARGED) {
            throw new IllegalStateException("Only a charged payment can be refunded, but the payment is " + status);
        }
        this.updatedAt = Require.notNull(now, "now");
        this.status = PaymentStatus.REFUNDED;
    }

    public UUID getId() {
        return id;
    }

    public UUID getPaymentRequestId() {
        return paymentRequestId;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Long getVersion() {
        return version;
    }
}
