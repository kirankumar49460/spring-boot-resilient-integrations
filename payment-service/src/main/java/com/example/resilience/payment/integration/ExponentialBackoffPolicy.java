package com.example.resilience.payment.integration;

import java.time.Duration;
import java.util.function.DoubleSupplier;

public class ExponentialBackoffPolicy {

    private final Duration initialDelay;
    private final Duration maximumDelay;
    private final double jitterFactor;
    private final DoubleSupplier randomValue;

    public ExponentialBackoffPolicy(
            Duration initialDelay,
            Duration maximumDelay,
            double jitterFactor,
            DoubleSupplier randomValue) {
        if (initialDelay.isNegative() || maximumDelay.isNegative()
                || maximumDelay.compareTo(initialDelay) < 0
                || jitterFactor < 0 || jitterFactor > 1) {
            throw new IllegalArgumentException("Invalid exponential backoff configuration");
        }
        this.initialDelay = initialDelay;
        this.maximumDelay = maximumDelay;
        this.jitterFactor = jitterFactor;
        this.randomValue = randomValue;
    }

    public Duration delay(int retryAttempt) {
        if (retryAttempt < 1) {
            throw new IllegalArgumentException("Retry attempt must be positive");
        }
        double baseMillis = Math.min(
                maximumDelay.toMillis(),
                initialDelay.toMillis() * Math.pow(2, retryAttempt - 1));
        double sample = randomValue.getAsDouble();
        if (sample < 0 || sample > 1) {
            throw new IllegalStateException("Backoff random sample must be between zero and one");
        }
        double jitter = (sample * 2 - 1) * jitterFactor;
        long delayMillis = Math.round(baseMillis * (1 + jitter));
        return Duration.ofMillis(Math.max(0, Math.min(maximumDelay.toMillis(), delayMillis)));
    }

    public Duration maximumDelay() {
        return maximumDelay;
    }
}
