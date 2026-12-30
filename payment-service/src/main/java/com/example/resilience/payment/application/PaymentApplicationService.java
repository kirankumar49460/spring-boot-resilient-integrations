package com.example.resilience.payment.application;

import com.example.resilience.payment.domain.IdempotencyConflictException;
import com.example.resilience.payment.domain.InvalidCurrencyException;
import com.example.resilience.payment.domain.PaymentNotFoundException;
import com.example.resilience.payment.dto.CreatePaymentRequest;
import com.example.resilience.payment.persistence.IdempotencyRecordEntity;
import com.example.resilience.payment.persistence.IdempotencyRecordRepository;
import com.example.resilience.payment.persistence.PaymentEntity;
import com.example.resilience.payment.persistence.PaymentPersistenceWriter;
import com.example.resilience.payment.persistence.PaymentRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.Currency;
import java.util.Optional;

@Service
public class PaymentApplicationService {

    private static final String CREATE_PAYMENT_OPERATION = "CREATE_PAYMENT";

    private final PaymentRepository paymentRepository;
    private final IdempotencyRecordRepository idempotencyRepository;
    private final PaymentPersistenceWriter persistenceWriter;
    private final PaymentRequestFingerprinter fingerprinter;

    public PaymentApplicationService(
            PaymentRepository paymentRepository,
            IdempotencyRecordRepository idempotencyRepository,
            PaymentPersistenceWriter persistenceWriter,
            PaymentRequestFingerprinter fingerprinter) {
        this.paymentRepository = paymentRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.persistenceWriter = persistenceWriter;
        this.fingerprinter = fingerprinter;
    }

    public PaymentRegistration register(
            String clientScope,
            String idempotencyKey,
            CreatePaymentRequest request) {
        validateCurrency(request.currency());
        String fingerprint = fingerprinter.fingerprint(clientScope, request);
        Optional<IdempotencyRecordEntity> existing = findIdempotencyRecord(clientScope, idempotencyKey);
        if (existing.isPresent()) {
            return replayOrReject(existing.get(), fingerprint);
        }

        try {
            return new PaymentRegistration(
                    persistenceWriter.create(clientScope, idempotencyKey, fingerprint, request),
                    false);
        } catch (DataIntegrityViolationException exception) {
            Optional<IdempotencyRecordEntity> racedRecord = findIdempotencyRecord(clientScope, idempotencyKey);
            if (racedRecord.isEmpty()) {
                throw exception;
            }
            return replayOrReject(racedRecord.get(), fingerprint);
        }
    }

    public PaymentEntity findByPaymentId(String paymentId, String clientScope) {
        return paymentRepository.findByPaymentIdAndClientScope(paymentId, clientScope)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
    }

    private Optional<IdempotencyRecordEntity> findIdempotencyRecord(
            String clientScope,
            String idempotencyKey) {
        return idempotencyRepository.findByClientScopeAndOperationAndIdempotencyKey(
                clientScope, CREATE_PAYMENT_OPERATION, idempotencyKey);
    }

    private PaymentRegistration replayOrReject(IdempotencyRecordEntity existing, String fingerprint) {
        if (!existing.getRequestFingerprint().equals(fingerprint)) {
            throw new IdempotencyConflictException();
        }
        PaymentEntity payment = paymentRepository.findById(existing.getPaymentInternalId())
                .orElseThrow(() -> new IllegalStateException(
                        "Idempotency record references a missing payment"));
        return new PaymentRegistration(payment, true);
    }

    private void validateCurrency(String currencyCode) {
        try {
            Currency.getInstance(currencyCode);
        } catch (IllegalArgumentException exception) {
            throw new InvalidCurrencyException();
        }
    }
}
