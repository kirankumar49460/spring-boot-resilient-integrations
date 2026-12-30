package com.example.resilience.payment.integration;

import com.example.resilience.payment.application.PaymentOperationDeadline;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

@Component
public class ProviderCallResilience {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProviderCallResilience.class);

    private final CircuitBreaker circuitBreaker;
    private final Bulkhead bulkhead;
    private final MeterRegistry meterRegistry;
    private final int maxAttempts;
    private final ExponentialBackoffPolicy backoffPolicy;
    private final Duration maximumRetryAfter;
    private final Duration minimumAttemptBudget;

    @Autowired
    public ProviderCallResilience(
            @Value("${payment.resilience.retry.max-attempts}") int maxAttempts,
            @Value("${payment.resilience.retry.initial-backoff}") Duration initialBackoff,
            @Value("${payment.resilience.retry.max-backoff}") Duration maximumBackoff,
            @Value("${payment.resilience.retry.jitter-factor}") double jitterFactor,
            @Value("${payment.resilience.retry.max-retry-after}") Duration maximumRetryAfter,
            @Value("${payment.provider.connection-timeout}") Duration connectionTimeout,
            @Value("${payment.provider.response-timeout}") Duration responseTimeout,
            @Value("${payment.resilience.circuit-breaker.failure-rate-threshold}") float failureRateThreshold,
            @Value("${payment.resilience.circuit-breaker.sliding-window-size}") int slidingWindowSize,
            @Value("${payment.resilience.circuit-breaker.minimum-number-of-calls}") int minimumNumberOfCalls,
            @Value("${payment.resilience.circuit-breaker.wait-duration-in-open-state}") Duration openStateDuration,
            @Value("${payment.resilience.bulkhead.max-concurrent-calls}") int maxConcurrentCalls,
            MeterRegistry meterRegistry) {
        this(
                maxAttempts,
                new ExponentialBackoffPolicy(
                        initialBackoff,
                        maximumBackoff,
                        jitterFactor,
                        () -> ThreadLocalRandom.current().nextDouble()),
                maximumRetryAfter,
                connectionTimeout.plus(responseTimeout),
                CircuitBreaker.of(
                        "payment-provider",
                        CircuitBreakerConfig.custom()
                                .failureRateThreshold(failureRateThreshold)
                                .slidingWindowSize(slidingWindowSize)
                                .minimumNumberOfCalls(minimumNumberOfCalls)
                                .waitDurationInOpenState(openStateDuration)
                                .permittedNumberOfCallsInHalfOpenState(3)
                                .build()),
                Bulkhead.of(
                        "payment-provider",
                        BulkheadConfig.custom()
                                .maxConcurrentCalls(maxConcurrentCalls)
                                .maxWaitDuration(Duration.ZERO)
                                .build()),
                meterRegistry);
    }

    ProviderCallResilience(
            int maxAttempts,
            Duration retryWait,
            Duration minimumAttemptBudget,
            CircuitBreaker circuitBreaker,
            Bulkhead bulkhead,
            MeterRegistry meterRegistry) {
        this(
                maxAttempts,
                new ExponentialBackoffPolicy(retryWait, retryWait, 0, () -> 0.5),
                Duration.ofSeconds(2),
                minimumAttemptBudget,
                circuitBreaker,
                bulkhead,
                meterRegistry);
    }

    ProviderCallResilience(
            int maxAttempts,
            ExponentialBackoffPolicy backoffPolicy,
            Duration maximumRetryAfter,
            Duration minimumAttemptBudget,
            CircuitBreaker circuitBreaker,
            Bulkhead bulkhead,
            MeterRegistry meterRegistry) {
        this.maxAttempts = maxAttempts;
        this.backoffPolicy = backoffPolicy;
        this.maximumRetryAfter = maximumRetryAfter;
        this.minimumAttemptBudget = minimumAttemptBudget;
        this.circuitBreaker = circuitBreaker;
        this.bulkhead = bulkhead;
        this.meterRegistry = meterRegistry;
        registerCircuitBreakerStateMetrics();
    }

    public ProviderHttpResponse execute(
            PaymentOperationDeadline deadline,
            Supplier<ProviderHttpResponse> providerCall) {
        RetryConfig retryConfig = RetryConfig.<ProviderHttpResponse>custom()
                .maxAttempts(maxAttempts)
                .intervalBiFunction((attempt, outcome) -> {
                    Throwable exception = outcome.isLeft() ? outcome.getLeft() : null;
                    if (exception instanceof RetryableProviderResponseException responseException
                            && responseException.retryAfter() != null) {
                        return responseException.retryAfter().toMillis();
                    }
                    return backoffPolicy.delay(attempt).toMillis();
                })
                .retryOnException(exception -> {
                    if (!isRetryable(exception)) {
                        return false;
                    }
                    Duration wait = exception instanceof RetryableProviderResponseException responseException
                            && responseException.retryAfter() != null
                            ? responseException.retryAfter()
                            : backoffPolicy.maximumDelay();
                    return deadline.remaining().compareTo(minimumAttemptBudget.plus(wait)) > 0;
                })
                .build();
        Retry retry = Retry.of("payment-provider", retryConfig);
        retry.getEventPublisher().onRetry(event -> {
            meterRegistry.counter("payment.provider.retries").increment();
            LOGGER.warn("Retrying provider payment on attempt {} after {}",
                    event.getNumberOfRetryAttempts() + 1,
                    event.getLastThrowable().getClass().getSimpleName());
        });
        Supplier<ProviderHttpResponse> retryingCall = Retry.decorateSupplier(
                retry,
                () -> {
                    ProviderHttpResponse response = providerCall.get();
                    if (response.status().is5xxServerError()) {
                        throw new RetryableProviderResponseException(response, null);
                    }
                    if (response.status().value() == 429) {
                        Duration retryAfter = RetryAfterPolicy.parse(response.retryAfter(), Instant.now())
                                .filter(delay -> delay.compareTo(maximumRetryAfter) <= 0)
                                .orElse(null);
                        if (retryAfter != null
                                && deadline.remaining().compareTo(minimumAttemptBudget.plus(retryAfter)) > 0) {
                            throw new RetryableProviderResponseException(response, retryAfter);
                        }
                    }
                    return response;
                });
        Supplier<ProviderHttpResponse> retryingRateLimitedCall = () -> {
            try {
                return retryingCall.get();
            } catch (RetryableProviderResponseException exception) {
                if (exception.response() != null && exception.response().status().value() == 429) {
                    return exception.response();
                }
                throw exception;
            }
        };
        Supplier<ProviderHttpResponse> circuitProtectedCall =
                CircuitBreaker.decorateSupplier(circuitBreaker, retryingRateLimitedCall);
        return bulkhead.executeSupplier(circuitProtectedCall);
    }

    private boolean isRetryable(Throwable exception) {
        if (exception instanceof ResourceAccessException) {
            return true;
        }
        if (exception instanceof RetryableProviderResponseException responseException) {
            return responseException.response() == null
                    || responseException.response().status().is5xxServerError()
                    || responseException.retryAfter() != null;
        }
        return false;
    }

    private void registerCircuitBreakerStateMetrics() {
        List.of(
                CircuitBreaker.State.CLOSED,
                CircuitBreaker.State.OPEN,
                CircuitBreaker.State.HALF_OPEN).forEach(state -> Gauge.builder(
                        "payment.provider.circuit.breaker.state",
                        circuitBreaker,
                        breaker -> breaker.getState() == state ? 1 : 0)
                .tag("state", state.name().toLowerCase(Locale.ROOT))
                .register(meterRegistry));
    }
}
