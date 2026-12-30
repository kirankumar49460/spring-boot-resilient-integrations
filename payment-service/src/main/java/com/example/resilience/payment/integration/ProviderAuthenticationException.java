package com.example.resilience.payment.integration;

public class ProviderAuthenticationException extends RuntimeException {

    public ProviderAuthenticationException(String message) {
        super(message);
    }
}
