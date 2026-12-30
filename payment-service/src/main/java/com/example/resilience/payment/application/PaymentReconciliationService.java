package com.example.resilience.payment.application;

import com.example.resilience.payment.domain.PaymentStatus;
import com.example.resilience.payment.integration.ProviderCallResilience;
import com.example.resilience.payment.integration.ProviderAuthenticationException;
import com.example.resilience.payment.integration.ExponentialBackoffPolicy;
import com.example.resilience.payment.integration.ProviderHttpResponse;
import com.example.resilience.payment.integration.ProviderPaymentClient;
import com.example.resilience.payment.integration.ProviderPaymentResponse;
import com.example.resilience.payment.integration.ProviderPaymentResultStatus;
import com.example.resilience.payment.integration.ProviderProtocolException;
import com.example.resilience.payment.integration.RetryableProviderResponseException;
import com.example.resilience.payment.integration.RetryAfterPolicy;
import com.example.resilience.payment.persistence.ReconciliationPersistenceWriter;
import com.example.resilience.payment.persistence.ReconciliationWorkItem;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.util.Assert;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class PaymentReconciliationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentReconciliationService.class);

    private final ReconciliationPersistenceWriter persistenceWriter;
    private final ProviderPaymentClient providerPaymentClient;
    private final ProviderCallResilience providerCallResilience;
    private final MeterRegistry meterRegistry;
    private final int maxAttempts;
    private final int batchSize;
    private final Duration leaseDuration;
    private final Duration operationTimeout;
    private final Duration maximumRetryAfter;
    private final ExponentialBackoffPolicy backoffPolicy;

    public PaymentReconciliationService(
            ReconciliationPersistenceWriter persistenceWriter,
            ProviderPaymentClient providerPaymentClient,
            ProviderCallResilience providerCallResilience,
            MeterRegistry meterRegistry,
            @Value("${payment.reconciliation.max-attempts:8}") int maxAttempts,
            @Value("${payment.reconciliation.batch-size:20}") int batchSize,
            @Value("${payment.reconciliation.lease-duration:10s}") Duration leaseDuration,
            @Value("${payment.provider.operation-timeout:5s}") Duration operationTimeout,
            @Value("${payment.reconciliation.retry.initial-backoff:1s}") Duration initialBackoff,
            @Value("${payment.reconciliation.retry.max-backoff:30s}") Duration maximumBackoff,
            @Value("${payment.reconciliation.retry.jitter-factor:0.2}") double jitterFactor,
            @Value("${payment.reconciliation.retry.max-retry-after:30s}") Duration maximumRetryAfter) {
        this.persistenceWriter = persistenceWriter;
        this.providerPaymentClient = providerPaymentClient;
        this.providerCallResilience = providerCallResilience;
        this.meterRegistry = meterRegistry;
        Assert.isTrue(maxAttempts > 0, "payment.reconciliation.max-attempts must be positive");
        Assert.isTrue(batchSize > 0, "payment.reconciliation.batch-size must be positive");
        Assert.isTrue(!leaseDuration.isZero() && !leaseDuration.isNegative(),
                "payment.reconciliation.lease-duration must be positive");
        this.maxAttempts = maxAttempts;
        this.batchSize = batchSize;
        this.leaseDuration = leaseDuration;
        this.operationTimeout = operationTimeout;
        this.maximumRetryAfter = maximumRetryAfter;
        this.backoffPolicy = new ExponentialBackoffPolicy(
                initialBackoff,
                maximumBackoff,
                jitterFactor,
                () -> ThreadLocalRandom.current().nextDouble());
    }

    @Scheduled(
            fixedDelayString = "${payment.reconciliation.poll-interval:1s}",
            initialDelayString = "${payment.reconciliation.poll-initial-delay:1s}")
    public void runOnce() {
        Instant now = Instant.now();
        persistenceWriter.recoverStaleProcessingPayments(
                now.minus(operationTimeout).minus(leaseDuration), batchSize);
        for (int i = 0; i < batchSize; i++) {
            var workItems = persistenceWriter.claimDueAttempts(
                    now, Instant.now(), leaseDuration, maxAttempts, 1);
            if (workItems.isEmpty()) {
                break;
            }
            reconcile(workItems.getFirst());
        }
    }

    private void reconcile(ReconciliationWorkItem workItem) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "error";
        try {
            OAuth2AuthorizedClient authorizedClient = providerPaymentClient.authorize();
            ProviderHttpResponse response = providerCallResilience.execute(
                    PaymentOperationDeadline.after(operationTimeout),
                    () -> providerPaymentClient.getPayment(
                            workItem.transactionReference(),
                            "reconciliation-" + workItem.attemptId(),
                            authorizedClient));
            outcome = handleResponse(workItem, response);
        } catch (ProviderAuthenticationException exception) {
            boolean recorded = persistenceWriter.requireManualInvestigation(
                    workItem, "PROVIDER_AUTHORIZATION_FAILED", "PROVIDER_AUTHORIZATION_FAILED");
            outcome = recorded ? "authorization_failure" : "superseded";
        } catch (ResourceAccessException
                 | ProviderProtocolException
                 | RetryableProviderResponseException
                 | CallNotPermittedException
                 | BulkheadFullException exception) {
            scheduleRetry(workItem, "PROVIDER_LOOKUP_UNAVAILABLE", null);
            outcome = "transient_error";
        } finally {
            sample.stop(Timer.builder("payment.reconciliation.duration")
                    .tag("outcome", outcome)
                    .register(meterRegistry));
            meterRegistry.counter("payment.reconciliation.attempts", "outcome", outcome).increment();
        }
    }

    private String handleResponse(ReconciliationWorkItem workItem, ProviderHttpResponse response) {
        HttpStatusCode status = response.status();
        if (status.is2xxSuccessful()) {
            ProviderPaymentResponse payment = response.payment();
            if (payment == null
                    || !workItem.transactionReference().equals(payment.transactionReference())
                    || payment.providerTransactionId() == null
                    || payment.providerTransactionId().isBlank()
                    || payment.status() == null) {
                scheduleRetry(workItem, "INVALID_PROVIDER_RESPONSE", null);
                return "invalid_response";
            }
            if (payment.status() == ProviderPaymentResultStatus.SUCCESS) {
                boolean recorded = persistenceWriter.recordResolution(
                        workItem,
                        PaymentStatus.SUCCESS,
                        payment.providerTransactionId(),
                        null,
                        "PROVIDER_CONFIRMED_SUCCESS");
                if (recorded) {
                    LOGGER.info("Payment reconciliation confirmed provider success");
                    return "confirmed_success";
                }
                return "superseded";
            }
            if (payment.status() == ProviderPaymentResultStatus.FAILED) {
                boolean recorded = persistenceWriter.recordResolution(
                        workItem,
                        PaymentStatus.FAILED,
                        payment.providerTransactionId(),
                        safeFailureCode(payment.failureCode()),
                        "PROVIDER_CONFIRMED_FAILURE");
                if (recorded) {
                    LOGGER.info("Payment reconciliation confirmed provider failure");
                    return "confirmed_failure";
                }
                return "superseded";
            }
            scheduleRetry(workItem, "INVALID_PROVIDER_STATUS", null);
            return "invalid_response";
        }

        if (status.value() == 404 || status.value() == 429 || status.is5xxServerError()) {
            scheduleRetry(workItem, "PROVIDER_HTTP_" + status.value(), response.retryAfter());
            return status.value() == 404 ? "not_found" : status.value() == 429 ? "rate_limited" : "server_error";
        }
        boolean recorded = persistenceWriter.requireManualInvestigation(
                workItem,
                "PROVIDER_LOOKUP_REJECTED",
                "PROVIDER_HTTP_" + status.value());
        return recorded ? "permanent_provider_error" : "superseded";
    }

    private void scheduleRetry(ReconciliationWorkItem workItem, String errorCode, String retryAfterHeader) {
        Duration delay = RetryAfterPolicy.parse(retryAfterHeader, Instant.now())
                .filter(retryAfter -> retryAfter.compareTo(maximumRetryAfter) <= 0)
                .orElseGet(() -> backoffPolicy.delay(workItem.attemptNumber()));
        persistenceWriter.scheduleRetry(
                workItem,
                Instant.now().plus(delay),
                maxAttempts,
                errorCode.toLowerCase(Locale.ROOT),
                errorCode);
    }

    private String safeFailureCode(String failureCode) {
        if (failureCode == null || !failureCode.matches("[A-Z0-9_]{1,80}")) {
            return "PROVIDER_PAYMENT_FAILED";
        }
        return failureCode;
    }
}
