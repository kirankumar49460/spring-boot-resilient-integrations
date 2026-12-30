package com.example.resilience.payment.dto;

import com.example.resilience.payment.domain.PaymentStatus;

public record PaymentStatusResponse(
        String paymentId,
        PaymentStatus status,
        String failureCode,
        String correlationId) {
}
