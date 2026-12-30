package com.example.resilience.provider.application;

public class ProviderPaymentNotFoundException extends RuntimeException {

    public ProviderPaymentNotFoundException(String transactionReference) {
        super("No provider payment exists for transaction reference " + transactionReference);
    }
}
