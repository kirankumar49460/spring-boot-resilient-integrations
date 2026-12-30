package com.example.resilience.payment.domain;

public class PaymentNotFoundException extends RuntimeException {

    public PaymentNotFoundException(String paymentId) {
        super("No payment exists for payment ID " + paymentId);
    }
}
