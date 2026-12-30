package com.example.resilience.payment.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReconciliationAttemptRepository extends JpaRepository<ReconciliationAttemptEntity, UUID> {

    @Query(value = """
            SELECT *
            FROM payment_service.reconciliation_attempts
            WHERE (status = 'PENDING' AND scheduled_at <= :now)
               OR (status = 'IN_PROGRESS' AND lease_expires_at <= :now)
            ORDER BY scheduled_at, id
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<ReconciliationAttemptEntity> lockDueAttempts(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize);

    List<ReconciliationAttemptEntity> findAllByPaymentIdOrderByAttemptNumberAsc(UUID paymentId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT attempt
            FROM ReconciliationAttemptEntity attempt
            WHERE attempt.id = :attemptId
            """)
    Optional<ReconciliationAttemptEntity> lockById(@Param("attemptId") UUID attemptId);

    @Query(value = """
            SELECT COUNT(DISTINCT payment.id)
            FROM payment_service.reconciliation_attempts attempt
            JOIN payment_service.payments payment ON payment.id = attempt.payment_id
            WHERE attempt.status = 'MANUAL' AND payment.status = 'UNKNOWN'
            """, nativeQuery = true)
    long countPendingManualInvestigations();
}
