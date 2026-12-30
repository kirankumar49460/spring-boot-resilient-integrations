package com.example.resilience.provider.application;

public class ProviderIdempotencyConflictException extends RuntimeException {

    public ProviderIdempotencyConflictException(String message) {
        super(message);
    }
}
