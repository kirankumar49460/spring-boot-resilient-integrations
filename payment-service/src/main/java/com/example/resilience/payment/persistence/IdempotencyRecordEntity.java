package com.example.resilience.payment.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "idempotency_records", schema = "payment_service")
public class IdempotencyRecordEntity {

    @Id
    private UUID id;

    @Column(name = "client_scope", nullable = false, length = 120)
    private String clientScope;

    @Column(nullable = false, length = 80)
    private String operation;

    @Column(name = "idempotency_key", nullable = false, length = 255)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", nullable = false, length = 64)
    private String requestFingerprint;

    @Column(name = "payment_internal_id", nullable = false)
    private UUID paymentInternalId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected IdempotencyRecordEntity() {
    }

    public IdempotencyRecordEntity(
            UUID id,
            String clientScope,
            String operation,
            String idempotencyKey,
            String requestFingerprint,
            UUID paymentInternalId,
            Instant createdAt) {
        this.id = id;
        this.clientScope = clientScope;
        this.operation = operation;
        this.idempotencyKey = idempotencyKey;
        this.requestFingerprint = requestFingerprint;
        this.paymentInternalId = paymentInternalId;
        this.createdAt = createdAt;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public UUID getPaymentInternalId() {
        return paymentInternalId;
    }
}
