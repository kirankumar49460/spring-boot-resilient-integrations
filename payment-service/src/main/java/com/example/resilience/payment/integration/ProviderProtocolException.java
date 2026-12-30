package com.example.resilience.payment.integration;

public class ProviderProtocolException extends RuntimeException {

    public ProviderProtocolException(String message, Throwable cause) {
        super(message, cause);
    }

    public ProviderProtocolException(String message) {
        super(message);
    }
}
