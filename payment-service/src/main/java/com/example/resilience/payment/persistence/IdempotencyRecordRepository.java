package com.example.resilience.payment.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecordEntity, UUID> {

    Optional<IdempotencyRecordEntity> findByClientScopeAndOperationAndIdempotencyKey(
            String clientScope,
            String operation,
            String idempotencyKey);
}
