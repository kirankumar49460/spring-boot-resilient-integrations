package com.example.resilience.provider.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface ProviderPaymentRepository extends JpaRepository<ProviderPaymentEntity, UUID> {

    Optional<ProviderPaymentEntity> findByMerchantIdAndIdempotencyKey(String merchantId, String idempotencyKey);

    Optional<ProviderPaymentEntity> findByMerchantIdAndTransactionReference(
            String merchantId,
            String transactionReference);

    Optional<ProviderPaymentEntity> findByTransactionReference(String transactionReference);
}
