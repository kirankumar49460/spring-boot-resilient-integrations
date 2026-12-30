package com.example.resilience.payment.application;

import com.example.resilience.payment.domain.PaymentStatus;
import com.example.resilience.payment.integration.ProviderAuthenticationException;
import com.example.resilience.payment.integration.ProviderCallResilience;
import com.example.resilience.payment.integration.ProviderHttpResponse;
import com.example.resilience.payment.integration.ProviderPaymentClient;
import com.example.resilience.payment.integration.ProviderPaymentResponse;
import com.example.resilience.payment.integration.ProviderPaymentResultStatus;
import com.example.resilience.payment.integration.ProviderProtocolException;
import com.example.resilience.payment.integration.RetryableProviderResponseException;
import com.example.resilience.payment.persistence.PaymentEntity;
import com.example.resilience.payment.persistence.PaymentPersistenceWriter;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;

@Service
public class PaymentExecutionService {

    private final PaymentApplicationService paymentApplicationService;
    private final PaymentPersistenceWriter persistenceWriter;
    private final ProviderPaymentClient providerPaymentClient;
    private final ProviderCallResilience providerCallResilience;
    private final Duration connectionTimeout;
    private final Duration responseTimeout;

    public PaymentExecutionService(
            PaymentApplicationService paymentApplicationService,
            PaymentPersistenceWriter persistenceWriter,
            ProviderPaymentClient providerPaymentClient,
            ProviderCallResilience providerCallResilience,
            @Value("${payment.provider.connection-timeout}") Duration connectionTimeout,
            @Value("${payment.provider.response-timeout}") Duration responseTimeout) {
        this.paymentApplicationService = paymentApplicationService;
        this.persistenceWriter = persistenceWriter;
        this.providerPaymentClient = providerPaymentClient;
        this.providerCallResilience = providerCallResilience;
        this.connectionTimeout = connectionTimeout;
        this.responseTimeout = responseTimeout;
    }

    public PaymentExecutionResult execute(
            PaymentRegistration registration,
            String clientScope,
            String idempotencyKey,
            String correlationId,
            PaymentOperationDeadline deadline) {
        PaymentEntity payment = registration.payment();
        if (payment.getStatus() != PaymentStatus.CREATED) {
            return resultForExisting(payment, registration.replayed());
        }
        if (deadline.isExpired()) {
            return recordNotSubmitted(payment.getPaymentId(), "OPERATION_DEADLINE_EXCEEDED", HttpStatus.SERVICE_UNAVAILABLE);
        }

        OAuth2AuthorizedClient authorizedClient;
        try {
            authorizedClient = providerPaymentClient.authorize();
        } catch (ProviderAuthenticationException exception) {
            return recordNotSubmitted(
                    payment.getPaymentId(), "PROVIDER_AUTHORIZATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE);
        }

        if (deadline.isExpired()) {
            return recordNotSubmitted(payment.getPaymentId(), "OPERATION_DEADLINE_EXCEEDED", HttpStatus.SERVICE_UNAVAILABLE);
        }
        Duration minimumAttemptBudget = connectionTimeout.multipliedBy(2).plus(responseTimeout);
        if (deadline.remaining().compareTo(minimumAttemptBudget) <= 0) {
            return recordNotSubmitted(payment.getPaymentId(), "OPERATION_DEADLINE_EXCEEDED", HttpStatus.SERVICE_UNAVAILABLE);
        }

        if (!persistenceWriter.tryStartProcessing(payment.getPaymentId())) {
            PaymentEntity latest = paymentApplicationService.findByPaymentId(
                    payment.getPaymentId(), clientScope);
            return resultForExisting(latest, true);
        }
        PaymentEntity processingPayment = paymentApplicationService.findByPaymentId(
                payment.getPaymentId(), clientScope);

        ProviderHttpResponse providerResponse;
        try {
            providerResponse = providerCallResilience.execute(
                    deadline,
                    () -> providerPaymentClient.createPayment(
                            processingPayment, idempotencyKey, correlationId, authorizedClient));
        } catch (CallNotPermittedException exception) {
            return transition(
                    processingPayment,
                    PaymentStatus.CREATED,
                    null,
                    "PROVIDER_CIRCUIT_OPEN",
                    "PROVIDER_CIRCUIT_OPEN",
                    HttpStatus.SERVICE_UNAVAILABLE);
        } catch (BulkheadFullException exception) {
            return transition(
                    processingPayment,
                    PaymentStatus.CREATED,
                    null,
                    "PROVIDER_CAPACITY_EXHAUSTED",
                    "PROVIDER_CAPACITY_EXHAUSTED",
                    HttpStatus.SERVICE_UNAVAILABLE);
        } catch (ResourceAccessException | ProviderProtocolException | RetryableProviderResponseException exception) {
            return transition(
                    processingPayment,
                    PaymentStatus.UNKNOWN,
                    null,
                    "PROVIDER_OUTCOME_UNKNOWN",
                    "AMBIGUOUS_PROVIDER_RESPONSE",
                    HttpStatus.ACCEPTED);
        }

        return mapProviderResponse(processingPayment, providerResponse, registration.replayed());
    }

    private PaymentExecutionResult mapProviderResponse(
            PaymentEntity payment,
            ProviderHttpResponse providerResponse,
            boolean replayed) {
        ProviderPaymentResponse providerPayment = providerResponse.payment();
        if (providerResponse.status().is2xxSuccessful()
                && isValidProviderSuccess(payment, providerPayment)) {
            return transition(
                    payment,
                    PaymentStatus.SUCCESS,
                    providerPayment.providerTransactionId(),
                    null,
                    "PROVIDER_CONFIRMED_SUCCESS",
                    replayed ? HttpStatus.OK : HttpStatus.CREATED);
        }
        if (providerResponse.status().value() == 422
                && providerPayment != null
                && providerPayment.status() == ProviderPaymentResultStatus.FAILED) {
            String failureCode = safeFailureCode(providerPayment.failureCode(), "PAYMENT_DECLINED");
            return transition(
                    payment,
                    PaymentStatus.FAILED,
                    providerPayment.providerTransactionId(),
                    failureCode,
                    "PROVIDER_CONFIRMED_FAILURE",
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }
        if (providerResponse.status().value() == 429) {
            PaymentExecutionResult result = transition(
                    payment,
                    PaymentStatus.CREATED,
                    null,
                    "PROVIDER_RATE_LIMITED",
                    "PROVIDER_RATE_LIMITED",
                    HttpStatus.TOO_MANY_REQUESTS);
            return new PaymentExecutionResult(result.payment(), result.responseStatus(), providerResponse.retryAfter());
        }
        if (providerResponse.status().value() == 400
                || providerResponse.status().value() == 401
                || providerResponse.status().value() == 403) {
            String failureCode = providerResponse.status().value() == 400
                    ? "PROVIDER_REQUEST_REJECTED"
                    : "PROVIDER_AUTHENTICATION_FAILED";
            return transition(
                    payment,
                    PaymentStatus.FAILED,
                    providerPayment == null ? null : providerPayment.providerTransactionId(),
                    failureCode,
                    failureCode,
                    HttpStatus.BAD_GATEWAY);
        }
        return transition(
                payment,
                PaymentStatus.UNKNOWN,
                null,
                "PROVIDER_OUTCOME_UNKNOWN",
                "AMBIGUOUS_PROVIDER_RESPONSE",
                HttpStatus.ACCEPTED);
    }

    private PaymentExecutionResult transition(
            PaymentEntity payment,
            PaymentStatus status,
            String providerTransactionId,
            String failureCode,
            String reason,
            HttpStatus responseStatus) {
        PaymentEntity updated = persistenceWriter.transition(
                payment.getPaymentId(), status, providerTransactionId, failureCode, reason);
        return new PaymentExecutionResult(updated, responseStatus, null);
    }

    private PaymentExecutionResult recordNotSubmitted(
            String paymentId,
            String failureCode,
            HttpStatus responseStatus) {
        PaymentEntity payment = persistenceWriter.recordFailureCodeIfCreated(paymentId, failureCode);
        return new PaymentExecutionResult(payment, responseStatus, null);
    }

    private PaymentExecutionResult resultForExisting(PaymentEntity payment, boolean replayed) {
        return switch (payment.getStatus()) {
            case SUCCESS -> new PaymentExecutionResult(
                    payment, replayed ? HttpStatus.OK : HttpStatus.CREATED, null);
            case FAILED -> new PaymentExecutionResult(
                    payment,
                    "PAYMENT_DECLINED".equals(payment.getFailureCode())
                            ? HttpStatus.UNPROCESSABLE_ENTITY
                            : HttpStatus.BAD_GATEWAY,
                    null);
            case PROCESSING, UNKNOWN -> new PaymentExecutionResult(payment, HttpStatus.ACCEPTED, null);
            case CREATED -> new PaymentExecutionResult(payment, HttpStatus.CREATED, null);
        };
    }

    private boolean isValidProviderSuccess(PaymentEntity payment, ProviderPaymentResponse providerPayment) {
        return providerPayment != null
                && providerPayment.status() == ProviderPaymentResultStatus.SUCCESS
                && payment.getTransactionReference().equals(providerPayment.transactionReference())
                && providerPayment.providerTransactionId() != null
                && !providerPayment.providerTransactionId().isBlank();
    }

    private String safeFailureCode(String failureCode, String fallback) {
        if (failureCode == null || !failureCode.matches("[A-Z0-9_]{1,80}")) {
            return fallback;
        }
        return failureCode;
    }
}
