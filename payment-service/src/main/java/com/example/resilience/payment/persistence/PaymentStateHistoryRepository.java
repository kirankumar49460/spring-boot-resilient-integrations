package com.example.resilience.payment.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface PaymentStateHistoryRepository extends JpaRepository<PaymentStateHistoryEntity, UUID> {

    long countByPaymentId(UUID paymentId);
}
