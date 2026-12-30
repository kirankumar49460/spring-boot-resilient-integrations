package com.example.resilience.payment.integration;

import com.example.resilience.payment.application.PaymentOperationDeadline;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderCallResilienceTests {

    @Test
    void retriesServerFailureAndReturnsSuccessfulResponse() {
        ProviderCallResilience resilience = newResilience(
                3, Duration.ofMillis(1), Duration.ofMillis(1),
                CircuitBreaker.ofDefaults("retry-success"), defaultBulkhead("retry-success"));
        AtomicInteger attempts = new AtomicInteger();

        ProviderHttpResponse response = resilience.execute(
                PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                () -> attempts.incrementAndGet() == 1
                        ? response(HttpStatus.BAD_GATEWAY)
                        : response(HttpStatus.CREATED));

        assertEquals(2, attempts.get());
        assertEquals(HttpStatus.CREATED, response.status());
    }

    @Test
    void stopsRetryingWhenDeadlineCannotFitAnotherAttempt() {
        ProviderCallResilience resilience = newResilience(
                3, Duration.ofMillis(1), Duration.ofSeconds(1),
                CircuitBreaker.ofDefaults("deadline"), defaultBulkhead("deadline"));
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(RetryableProviderResponseException.class, () -> resilience.execute(
                PaymentOperationDeadline.after(Duration.ofMillis(100)),
                () -> {
                    attempts.incrementAndGet();
                    return response(HttpStatus.SERVICE_UNAVAILABLE);
                }));

        assertEquals(1, attempts.get());
    }

    @Test
    void retriesRateLimitOnlyWhenRetryAfterFitsTheOperationDeadline() {
        ProviderCallResilience resilience = newResilience(
                3, Duration.ofMillis(1), Duration.ofMillis(1),
                CircuitBreaker.ofDefaults("rate-limit-retry"), defaultBulkhead("rate-limit-retry"));
        AtomicInteger attempts = new AtomicInteger();

        ProviderHttpResponse response = resilience.execute(
                PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                () -> attempts.incrementAndGet() == 1
                        ? new ProviderHttpResponse(HttpStatus.TOO_MANY_REQUESTS, "0", null)
                        : response(HttpStatus.CREATED));

        assertEquals(2, attempts.get());
        assertEquals(HttpStatus.CREATED, response.status());
    }

    @Test
    void returnsRateLimitWithoutRetryWhenRetryAfterIsMissingOrExceedsMaximum() {
        ProviderCallResilience resilience = newResilience(
                3, Duration.ofMillis(1), Duration.ofMillis(1),
                CircuitBreaker.ofDefaults("rate-limit-no-retry"), defaultBulkhead("rate-limit-no-retry"));
        AtomicInteger attempts = new AtomicInteger();

        ProviderHttpResponse response = resilience.execute(
                PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                () -> {
                    attempts.incrementAndGet();
                    return new ProviderHttpResponse(HttpStatus.TOO_MANY_REQUESTS, "3", null);
                });

        assertEquals(1, attempts.get());
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.status());
    }

    @Test
    void exponentialBackoffAppliesJitterAndCapsDelay() {
        ExponentialBackoffPolicy minimumJitter = new ExponentialBackoffPolicy(
                Duration.ofMillis(100), Duration.ofMillis(250), 0.2, () -> 0);
        ExponentialBackoffPolicy centeredJitter = new ExponentialBackoffPolicy(
                Duration.ofMillis(100), Duration.ofMillis(250), 0.2, () -> 0.5);
        ExponentialBackoffPolicy maximumJitter = new ExponentialBackoffPolicy(
                Duration.ofMillis(100), Duration.ofMillis(250), 0.2, () -> 1);

        assertEquals(Duration.ofMillis(80), minimumJitter.delay(1));
        assertEquals(Duration.ofMillis(100), centeredJitter.delay(1));
        assertEquals(Duration.ofMillis(120), maximumJitter.delay(1));
        assertEquals(Duration.ofMillis(250), maximumJitter.delay(5));
    }

    @Test
    void parsesDeltaAndHttpDateRetryAfterValues() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                now.plusSeconds(5).atZone(ZoneOffset.UTC));

        assertEquals(Duration.ofSeconds(5), RetryAfterPolicy.parse("5", now).orElseThrow());
        assertEquals(Duration.ofSeconds(5), RetryAfterPolicy.parse(httpDate, now).orElseThrow());
        assertTrue(RetryAfterPolicy.parse("not-a-date", now).isEmpty());
    }

    @Test
    void openCircuitRejectsCallBeforeContactingProvider() {
        CircuitBreaker breaker = CircuitBreaker.of(
                "open-circuit",
                CircuitBreakerConfig.custom()
                        .failureRateThreshold(50)
                        .slidingWindowSize(1)
                        .minimumNumberOfCalls(1)
                        .waitDurationInOpenState(Duration.ofSeconds(10))
                        .build());
        ProviderCallResilience resilience = newResilience(
                1, Duration.ZERO, Duration.ZERO, breaker, defaultBulkhead("open-circuit"));

        assertThrows(RetryableProviderResponseException.class, () -> resilience.execute(
                PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                () -> response(HttpStatus.SERVICE_UNAVAILABLE)));

        AtomicInteger attempts = new AtomicInteger();
        assertThrows(CallNotPermittedException.class, () -> resilience.execute(
                PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                () -> {
                    attempts.incrementAndGet();
                    return response(HttpStatus.CREATED);
                }));
        assertEquals(0, attempts.get());
    }

    @Test
    void halfOpenCircuitClosesAfterThreeSuccessfulProbeCalls() {
        CircuitBreaker breaker = CircuitBreaker.of(
                "half-open-recovery",
                CircuitBreakerConfig.custom()
                        .permittedNumberOfCallsInHalfOpenState(3)
                        .build());
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();
        ProviderCallResilience resilience = newResilience(
                1, Duration.ZERO, Duration.ZERO, breaker, defaultBulkhead("half-open-recovery"));

        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState());
        for (int probe = 0; probe < 3; probe++) {
            ProviderHttpResponse response = resilience.execute(
                    PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                    () -> response(HttpStatus.CREATED));
            assertEquals(HttpStatus.CREATED, response.status());
        }

        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    @Test
    void bulkheadRejectsConcurrentCallWithoutWaiting() throws Exception {
        Bulkhead bulkhead = Bulkhead.of(
                "saturated",
                BulkheadConfig.custom()
                        .maxConcurrentCalls(1)
                        .maxWaitDuration(Duration.ZERO)
                        .build());
        ProviderCallResilience resilience = newResilience(
                1, Duration.ZERO, Duration.ZERO,
                CircuitBreaker.ofDefaults("saturated"), bulkhead);
        CountDownLatch enteredProvider = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            Future<ProviderHttpResponse> inFlight = executor.submit(() -> resilience.execute(
                    PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                    () -> {
                        enteredProvider.countDown();
                        try {
                            assertTrue(releaseProvider.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Test provider call was interrupted", exception);
                        }
                        return response(HttpStatus.CREATED);
                    }));
            assertTrue(enteredProvider.await(5, TimeUnit.SECONDS));

            assertThrows(BulkheadFullException.class, () -> resilience.execute(
                    PaymentOperationDeadline.after(Duration.ofSeconds(5)),
                    () -> response(HttpStatus.CREATED)));

            releaseProvider.countDown();
            assertEquals(HttpStatus.CREATED, inFlight.get(5, TimeUnit.SECONDS).status());
        } finally {
            releaseProvider.countDown();
            executor.shutdownNow();
        }
    }

    private ProviderCallResilience newResilience(
            int maxAttempts,
            Duration retryWait,
            Duration attemptBudget,
            CircuitBreaker circuitBreaker,
            Bulkhead bulkhead) {
        return new ProviderCallResilience(
                maxAttempts, retryWait, attemptBudget, circuitBreaker, bulkhead, new SimpleMeterRegistry());
    }

    private Bulkhead defaultBulkhead(String name) {
        return Bulkhead.of(name, BulkheadConfig.ofDefaults());
    }

    private ProviderHttpResponse response(HttpStatus status) {
        return new ProviderHttpResponse(status, null, null);
    }
}
