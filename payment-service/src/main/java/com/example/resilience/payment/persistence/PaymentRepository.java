package com.example.resilience.payment.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<PaymentEntity, UUID> {

    Optional<PaymentEntity> findByPaymentId(String paymentId);

    @Query("""
            SELECT payment
            FROM PaymentEntity payment
            WHERE payment.paymentId = :paymentId
              AND EXISTS (
                  SELECT record.id
                  FROM IdempotencyRecordEntity record
                  WHERE record.paymentInternalId = payment.id
                    AND record.clientScope = :clientScope
                    AND record.operation = 'CREATE_PAYMENT'
              )
            """)
    Optional<PaymentEntity> findByPaymentIdAndClientScope(
            @Param("paymentId") String paymentId,
            @Param("clientScope") String clientScope);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE payment_service.payments
            SET status = 'PROCESSING', updated_at = :updatedAt, failure_code = NULL, version = version + 1
            WHERE payment_id = :paymentId AND status = 'CREATED'
            """, nativeQuery = true)
    int claimForProcessing(@Param("paymentId") String paymentId, @Param("updatedAt") Instant updatedAt);

    @Query(value = """
            SELECT *
            FROM payment_service.payments
            WHERE status = 'PROCESSING' AND updated_at <= :staleBefore
            ORDER BY updated_at, id
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<PaymentEntity> lockStaleProcessingPayments(
            @Param("staleBefore") Instant staleBefore,
            @Param("batchSize") int batchSize);
}
