package com.example.resilience.provider.application;

import com.example.resilience.provider.domain.ProviderPaymentStatus;
import com.example.resilience.provider.domain.ProviderScenario;
import com.example.resilience.provider.dto.CreateProviderPaymentRequest;
import com.example.resilience.provider.dto.ProviderPaymentResponse;
import com.example.resilience.provider.persistence.ProviderPaymentEntity;
import com.example.resilience.provider.persistence.ProviderPaymentRepository;
import com.example.resilience.provider.persistence.ProviderPaymentWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class ProviderPaymentService {

    private final ProviderPaymentRepository repository;
    private final ProviderPaymentWriter writer;
    private final ProviderRequestFingerprinter fingerprinter;
    private final ScenarioSelector scenarioSelector;
    private final Duration slowResponseDelay;

    public ProviderPaymentService(
            ProviderPaymentRepository repository,
            ProviderPaymentWriter writer,
            ProviderRequestFingerprinter fingerprinter,
            ScenarioSelector scenarioSelector,
            @Value("${mock-provider.slow-response-delay:5s}") Duration slowResponseDelay) {
        this.repository = repository;
        this.writer = writer;
        this.fingerprinter = fingerprinter;
        this.scenarioSelector = scenarioSelector;
        this.slowResponseDelay = slowResponseDelay;
    }

    public ProviderPaymentSubmission create(
            String merchantId,
            String idempotencyKey,
            CreateProviderPaymentRequest request) {
        String fingerprint = fingerprinter.fingerprint(merchantId, request);
        Optional<ProviderPaymentEntity> existing = repository.findByMerchantIdAndIdempotencyKey(
                merchantId, idempotencyKey);
        if (existing.isPresent()) {
            return replayOrReject(existing.get(), fingerprint);
        }

        ProviderScenario scenario = scenarioSelector.current();
        switch (scenario) {
            case TEMPORARY_FAILURE ->
                    throw new ProviderSimulationException(HttpStatus.SERVICE_UNAVAILABLE,
                            "The simulated provider is temporarily unavailable", false);
            case CONNECTION_FAILURE ->
                    throw new ProviderSimulationException(HttpStatus.BAD_GATEWAY,
                            "The simulated provider connection failed", false);
            case RATE_LIMITED ->
                    throw new ProviderSimulationException(HttpStatus.TOO_MANY_REQUESTS,
                            "The simulated provider rate limit was exceeded", true);
            case UNAUTHORIZED ->
                    throw new ProviderSimulationException(HttpStatus.UNAUTHORIZED,
                            "The simulated provider rejected authentication", false);
            default -> {
            }
        }

        boolean declined = scenario == ProviderScenario.PERMANENT_FAILURE;
        ProviderPaymentEntity persisted = persistOrResolveRace(
                merchantId, idempotencyKey, fingerprint, request, declined);
        ProviderPaymentSubmission submission = toSubmission(persisted, false,
                scenario == ProviderScenario.SUCCESS_WITH_LOST_RESPONSE);

        if (scenario == ProviderScenario.SLOW_RESPONSE) {
            delayResponse();
        }
        return submission;
    }

    public ProviderPaymentResponse findByTransactionReference(String merchantId, String transactionReference) {
        return repository.findByMerchantIdAndTransactionReference(merchantId, transactionReference)
                .map(this::toResponse)
                .orElseThrow(() -> new ProviderPaymentNotFoundException(transactionReference));
    }

    private ProviderPaymentEntity persistOrResolveRace(
            String merchantId,
            String idempotencyKey,
            String fingerprint,
            CreateProviderPaymentRequest request,
            boolean declined) {
        ProviderPaymentStatus status = declined ? ProviderPaymentStatus.FAILED : ProviderPaymentStatus.SUCCESS;
        String failureCode = declined ? "PAYMENT_DECLINED" : null;
        ProviderPaymentEntity candidate = new ProviderPaymentEntity(
                UUID.randomUUID(),
                merchantId,
                idempotencyKey,
                fingerprint,
                request.transactionReference(),
                request.orderId(),
                request.amount(),
                request.currency(),
                status,
                "PTX-" + UUID.randomUUID(),
                failureCode,
                Instant.now());
        try {
            return writer.persist(candidate);
        } catch (DataIntegrityViolationException exception) {
            Optional<ProviderPaymentEntity> idempotentRecord =
                    repository.findByMerchantIdAndIdempotencyKey(merchantId, idempotencyKey);
            if (idempotentRecord.isPresent()) {
                ProviderPaymentEntity stored = idempotentRecord.get();
                if (!stored.getRequestFingerprint().equals(fingerprint)) {
                    throw new ProviderIdempotencyConflictException(
                            "Idempotency-Key was already used with a different request");
                }
                return stored;
            }
            if (repository.findByTransactionReference(request.transactionReference()).isPresent()) {
                throw new ProviderIdempotencyConflictException(
                        "Transaction reference is already associated with another payment");
            }
            throw exception;
        }
    }

    private ProviderPaymentSubmission replayOrReject(ProviderPaymentEntity existing, String fingerprint) {
        if (!existing.getRequestFingerprint().equals(fingerprint)) {
            throw new ProviderIdempotencyConflictException(
                    "Idempotency-Key was already used with a different request");
        }
        return toSubmission(existing, true, false);
    }

    private ProviderPaymentSubmission toSubmission(
            ProviderPaymentEntity payment,
            boolean replayed,
            boolean responseLost) {
        return new ProviderPaymentSubmission(toResponse(payment), replayed, responseLost);
    }

    private ProviderPaymentResponse toResponse(ProviderPaymentEntity payment) {
        return new ProviderPaymentResponse(
                payment.getTransactionReference(),
                payment.getProviderTransactionId(),
                payment.getStatus(),
                payment.getFailureCode());
    }

    private void delayResponse() {
        try {
            Thread.sleep(slowResponseDelay.toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Provider response delay was interrupted", exception);
        }
    }
}
