package com.example.resilience.payment.dto;

import com.example.resilience.payment.domain.PaymentStatus;

import java.math.BigDecimal;

public record PaymentResponse(
        String paymentId,
        String orderId,
        BigDecimal amount,
        String currency,
        PaymentStatus status,
        String providerTransactionId,
        String failureCode,
        String correlationId) {
}
