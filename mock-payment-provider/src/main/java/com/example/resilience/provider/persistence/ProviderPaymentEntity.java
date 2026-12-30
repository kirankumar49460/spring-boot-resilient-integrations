package com.example.resilience.provider.persistence;

import com.example.resilience.provider.domain.ProviderPaymentStatus;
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
@Table(name = "provider_payments", schema = "mock_provider")
public class ProviderPaymentEntity {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false, length = 120)
    private String merchantId;

    @Column(name = "idempotency_key", nullable = false, length = 255)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", nullable = false, length = 64)
    private String requestFingerprint;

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
    private ProviderPaymentStatus status;

    @Column(name = "provider_transaction_id", nullable = false, length = 120)
    private String providerTransactionId;

    @Column(name = "failure_code", length = 80)
    private String failureCode;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Version
    @Column(nullable = false)
    private long version;

    protected ProviderPaymentEntity() {
    }

    public ProviderPaymentEntity(
            UUID id,
            String merchantId,
            String idempotencyKey,
            String requestFingerprint,
            String transactionReference,
            String orderId,
            BigDecimal amount,
            String currency,
            ProviderPaymentStatus status,
            String providerTransactionId,
            String failureCode,
            Instant createdAt) {
        this.id = id;
        this.merchantId = merchantId;
        this.idempotencyKey = idempotencyKey;
        this.requestFingerprint = requestFingerprint;
        this.transactionReference = transactionReference;
        this.orderId = orderId;
        this.amount = amount;
        this.currency = currency;
        this.status = status;
        this.providerTransactionId = providerTransactionId;
        this.failureCode = failureCode;
        this.createdAt = createdAt;
    }

    public String getMerchantId() {
        return merchantId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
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

    public ProviderPaymentStatus getStatus() {
        return status;
    }

    public String getProviderTransactionId() {
        return providerTransactionId;
    }

    public String getFailureCode() {
        return failureCode;
    }
}
