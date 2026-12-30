package com.example.resilience.provider.dto;

import com.example.resilience.provider.domain.ProviderPaymentStatus;

public record ProviderPaymentResponse(
        String transactionReference,
        String providerTransactionId,
        ProviderPaymentStatus status,
        String failureCode) {
}
