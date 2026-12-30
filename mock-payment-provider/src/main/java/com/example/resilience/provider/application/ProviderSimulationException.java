package com.example.resilience.provider.application;

import org.springframework.http.HttpStatus;

public class ProviderSimulationException extends RuntimeException {

    private final HttpStatus status;
    private final boolean retryAfter;

    public ProviderSimulationException(HttpStatus status, String message, boolean retryAfter) {
        super(message);
        this.status = status;
        this.retryAfter = retryAfter;
    }

    public HttpStatus status() {
        return status;
    }

    public boolean retryAfter() {
        return retryAfter;
    }
}
