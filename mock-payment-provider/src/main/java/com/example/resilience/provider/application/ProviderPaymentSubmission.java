package com.example.resilience.provider.application;

import com.example.resilience.provider.dto.ProviderPaymentResponse;

public record ProviderPaymentSubmission(
        ProviderPaymentResponse response,
        boolean replayed,
        boolean responseLost) {
}
