package com.example.resilience.payment.integration;

public record ProviderPaymentResponse(
        String transactionReference,
        String providerTransactionId,
        ProviderPaymentResultStatus status,
        String failureCode) {
}
