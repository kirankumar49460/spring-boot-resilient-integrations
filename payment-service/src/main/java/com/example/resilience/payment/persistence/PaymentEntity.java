package com.example.resilience.payment.persistence;

import com.example.resilience.payment.domain.PaymentStateMachine;
import com.example.resilience.payment.domain.PaymentStatus;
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
@Table(name = "payments", schema = "payment_service")
public class PaymentEntity {

    @Id
    private UUID id;

    @Column(name = "payment_id", nullable = false, unique = true, length = 80)
    private String paymentId;

    @Column(name = "transaction_reference", nullable = false, unique = true, length = 120)
    private String transactionReference;

    @Column(name = "order_id", nullable = false, length = 120)
    private String orderId;

    @Column(nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentStatus status;

    @Column(name = "provider_transaction_id", length = 120)
    private String providerTransactionId;

    @Column(name = "failure_code", length = 80)
    private String failureCode;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    private long version;

    protected PaymentEntity() {
    }

    public PaymentEntity(
            UUID id,
            String paymentId,
            String transactionReference,
            String orderId,
            BigDecimal amount,
            String currency,
            Instant createdAt) {
        this.id = id;
        this.paymentId = paymentId;
        this.transactionReference = transactionReference;
        this.orderId = orderId;
        this.amount = amount;
        this.currency = currency;
        this.status = PaymentStatus.CREATED;
        this.createdAt = createdAt;
        this.updatedAt = createdAt;
    }

    public void transitionTo(PaymentStatus nextStatus) {
        PaymentStateMachine.requireTransition(status, nextStatus);
        status = nextStatus;
        updatedAt = Instant.now();
    }

    public void transitionTo(PaymentStatus nextStatus, String providerTransactionId) {
        transitionTo(nextStatus, providerTransactionId, null);
    }

    public void transitionTo(PaymentStatus nextStatus, String providerTransactionId, String failureCode) {
        transitionTo(nextStatus);
        if (providerTransactionId != null) {
            this.providerTransactionId = providerTransactionId;
        }
        this.failureCode = failureCode;
    }

    public void recordFailureCode(String failureCode) {
        this.failureCode = failureCode;
        this.updatedAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public String getPaymentId() {
        return paymentId;
    }

    public String getTransactionReference() {
        return transactionReference;
    }

    public String getOrderId() {
        return orderId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getProviderTransactionId() {
        return providerTransactionId;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
