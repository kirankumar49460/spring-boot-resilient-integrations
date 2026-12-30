package com.example.resilience.payment.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "reconciliation_attempts", schema = "payment_service")
public class ReconciliationAttemptEntity {

    @Id
    private UUID id;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(length = 40)
    private String outcome;

    @Column(name = "error_code", length = 80)
    private String errorCode;

    @Column(name = "scheduled_at", nullable = false)
    private Instant scheduledAt;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "claim_token")
    private UUID claimToken;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ReconciliationAttemptStatus status;

    protected ReconciliationAttemptEntity() {
    }

    public ReconciliationAttemptEntity(UUID id, UUID paymentId, int attemptNumber, Instant scheduledAt) {
        this.id = id;
        this.paymentId = paymentId;
        this.attemptNumber = attemptNumber;
        this.scheduledAt = scheduledAt;
        this.status = ReconciliationAttemptStatus.PENDING;
    }

    public void claim(Instant now, Instant leaseExpiresAt, UUID claimToken, boolean reclaim) {
        if (reclaim) {
            attemptNumber++;
        }
        status = ReconciliationAttemptStatus.IN_PROGRESS;
        startedAt = now;
        this.leaseExpiresAt = leaseExpiresAt;
        this.claimToken = claimToken;
    }

    public void complete(Instant now, String outcome, String errorCode) {
        status = ReconciliationAttemptStatus.COMPLETED;
        completedAt = now;
        this.outcome = outcome;
        this.errorCode = errorCode;
        leaseExpiresAt = null;
        claimToken = null;
    }

    public void requireManualInvestigation(Instant now, String outcome, String errorCode) {
        status = ReconciliationAttemptStatus.MANUAL;
        completedAt = now;
        this.outcome = outcome;
        this.errorCode = errorCode;
        leaseExpiresAt = null;
        claimToken = null;
    }

    public boolean isClaimedBy(UUID token) {
        return status == ReconciliationAttemptStatus.IN_PROGRESS && token.equals(claimToken);
    }

    public UUID getId() {
        return id;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public int getAttemptNumber() {
        return attemptNumber;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public UUID getClaimToken() {
        return claimToken;
    }

    public ReconciliationAttemptStatus getStatus() {
        return status;
    }
}
