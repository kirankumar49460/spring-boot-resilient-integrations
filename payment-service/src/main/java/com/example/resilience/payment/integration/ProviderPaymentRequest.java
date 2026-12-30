package com.example.resilience.payment.integration;

import java.math.BigDecimal;

public record ProviderPaymentRequest(
        String transactionReference,
        String orderId,
        BigDecimal amount,
        String currency) {
}
