package com.example.resilience.payment.domain;

public enum PaymentStatus {
    CREATED,
    PROCESSING,
    SUCCESS,
    FAILED,
    UNKNOWN
}
