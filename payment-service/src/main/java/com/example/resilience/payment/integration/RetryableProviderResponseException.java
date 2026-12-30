package com.example.resilience.payment.integration;

import java.time.Duration;

public class RetryableProviderResponseException extends RuntimeException {

    private final ProviderHttpResponse response;
    private final Duration retryAfter;

    public RetryableProviderResponseException() {
        this(null, null);
    }

    public RetryableProviderResponseException(ProviderHttpResponse response, Duration retryAfter) {
        super("Provider returned a retryable response");
        this.response = response;
        this.retryAfter = retryAfter;
    }

    public ProviderHttpResponse response() {
        return response;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
