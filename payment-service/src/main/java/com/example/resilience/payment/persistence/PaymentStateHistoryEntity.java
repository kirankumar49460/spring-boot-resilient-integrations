package com.example.resilience.payment.persistence;

import com.example.resilience.payment.domain.PaymentStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_state_history", schema = "payment_service")
public class PaymentStateHistoryEntity {

    @Id
    private UUID id;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_status", length = 20)
    private PaymentStatus fromStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_status", nullable = false, length = 20)
    private PaymentStatus toStatus;

    @Column(nullable = false, length = 120)
    private String reason;

    @Column(name = "changed_at", nullable = false)
    private Instant changedAt;

    protected PaymentStateHistoryEntity() {
    }

    public PaymentStateHistoryEntity(
            UUID id,
            UUID paymentId,
            PaymentStatus fromStatus,
            PaymentStatus toStatus,
            String reason,
            Instant changedAt) {
        this.id = id;
        this.paymentId = paymentId;
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
        this.reason = reason;
        this.changedAt = changedAt;
    }
}
