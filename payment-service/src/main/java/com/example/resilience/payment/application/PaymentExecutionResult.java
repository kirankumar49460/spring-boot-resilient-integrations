package com.example.resilience.payment.application;

import com.example.resilience.payment.persistence.PaymentEntity;
import org.springframework.http.HttpStatus;

public record PaymentExecutionResult(
        PaymentEntity payment,
        HttpStatus responseStatus,
        String retryAfter) {
}
