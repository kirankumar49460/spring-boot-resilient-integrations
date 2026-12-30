package com.example.resilience.payment.persistence;

import java.util.UUID;

public record ReconciliationWorkItem(
        UUID attemptId,
        UUID paymentInternalId,
        String paymentId,
        String transactionReference,
        int attemptNumber,
        UUID claimToken) {
}
