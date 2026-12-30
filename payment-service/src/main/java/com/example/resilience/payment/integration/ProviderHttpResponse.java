package com.example.resilience.payment.integration;

import org.springframework.http.HttpStatusCode;

public record ProviderHttpResponse(
        HttpStatusCode status,
        String retryAfter,
        ProviderPaymentResponse payment) {
}
