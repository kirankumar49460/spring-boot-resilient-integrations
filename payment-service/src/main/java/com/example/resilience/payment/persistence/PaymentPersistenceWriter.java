package com.example.resilience.payment.persistence;

import com.example.resilience.payment.dto.CreatePaymentRequest;
import com.example.resilience.payment.domain.PaymentNotFoundException;
import com.example.resilience.payment.domain.PaymentStatus;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.beans.factory.annotation.Value;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class PaymentPersistenceWriter {

    private static final String CREATE_PAYMENT_OPERATION = "CREATE_PAYMENT";

    private final PaymentRepository paymentRepository;
    private final IdempotencyRecordRepository idempotencyRepository;
    private final PaymentStateHistoryRepository historyRepository;
    private final ReconciliationAttemptRepository reconciliationRepository;
    private final MeterRegistry meterRegistry;
    private final Duration reconciliationInitialDelay;

    public PaymentPersistenceWriter(
            PaymentRepository paymentRepository,
            IdempotencyRecordRepository idempotencyRepository,
            PaymentStateHistoryRepository historyRepository,
            ReconciliationAttemptRepository reconciliationRepository,
            MeterRegistry meterRegistry,
            @Value("${payment.reconciliation.initial-delay:2s}") Duration reconciliationInitialDelay) {
        this.paymentRepository = paymentRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.historyRepository = historyRepository;
        this.reconciliationRepository = reconciliationRepository;
        this.meterRegistry = meterRegistry;
        this.reconciliationInitialDelay = reconciliationInitialDelay;
    }

    @Transactional
    public PaymentEntity create(
            String clientScope,
            String idempotencyKey,
            String requestFingerprint,
            CreatePaymentRequest request) {
        Instant now = Instant.now();
        PaymentEntity payment = paymentRepository.saveAndFlush(new PaymentEntity(
                UUID.randomUUID(),
                "PAY-" + UUID.randomUUID(),
                "PAYREF-" + UUID.randomUUID(),
                request.orderId(),
                request.amount(),
                request.currency(),
                now));
        idempotencyRepository.saveAndFlush(new IdempotencyRecordEntity(
                UUID.randomUUID(),
                clientScope,
                CREATE_PAYMENT_OPERATION,
                idempotencyKey,
                requestFingerprint,
                payment.getId(),
                now));
        historyRepository.save(new PaymentStateHistoryEntity(
                UUID.randomUUID(),
                payment.getId(),
                null,
                payment.getStatus(),
                "PAYMENT_CREATED",
                now));
        recordStatusMetricAfterCommit(payment.getStatus());
        return payment;
    }

    @Transactional
    public PaymentEntity transition(
            String paymentId,
            PaymentStatus nextStatus,
            String providerTransactionId,
            String reason) {
        return transition(paymentId, nextStatus, providerTransactionId, null, reason);
    }

    @Transactional
    public PaymentEntity transition(
            String paymentId,
            PaymentStatus nextStatus,
            String providerTransactionId,
            String failureCode,
            String reason) {
        PaymentEntity payment = paymentRepository.findByPaymentId(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        PaymentStatus previousStatus = payment.getStatus();
        payment.transitionTo(nextStatus, providerTransactionId, failureCode);
        PaymentEntity savedPayment = paymentRepository.saveAndFlush(payment);
        historyRepository.saveAndFlush(new PaymentStateHistoryEntity(
                UUID.randomUUID(),
                savedPayment.getId(),
                previousStatus,
                nextStatus,
                reason,
                savedPayment.getUpdatedAt()));
        if (nextStatus == PaymentStatus.UNKNOWN) {
            reconciliationRepository.saveAndFlush(new ReconciliationAttemptEntity(
                    UUID.randomUUID(),
                    savedPayment.getId(),
                    1,
                    Instant.now().plus(reconciliationInitialDelay)));
        }
        recordStatusMetricAfterCommit(nextStatus);
        return savedPayment;
    }

    @Transactional
    public boolean tryStartProcessing(String paymentId) {
        Instant now = Instant.now();
        int updatedRows = paymentRepository.claimForProcessing(paymentId, now);
        if (updatedRows == 0) {
            return false;
        }
        PaymentEntity payment = paymentRepository.findByPaymentId(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        historyRepository.saveAndFlush(new PaymentStateHistoryEntity(
                UUID.randomUUID(),
                payment.getId(),
                PaymentStatus.CREATED,
                PaymentStatus.PROCESSING,
                "PROVIDER_SUBMISSION",
                now));
        recordStatusMetricAfterCommit(PaymentStatus.PROCESSING);
        return true;
    }

    @Transactional
    public PaymentEntity recordFailureCodeIfCreated(String paymentId, String failureCode) {
        PaymentEntity payment = paymentRepository.findByPaymentId(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        if (payment.getStatus() == PaymentStatus.CREATED) {
            payment.recordFailureCode(failureCode);
            return paymentRepository.saveAndFlush(payment);
        }
        return payment;
    }

    private void recordStatusMetricAfterCommit(PaymentStatus status) {
        Runnable record = () -> meterRegistry.counter(
                "payment.status.transitions", "status", status.name()).increment();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    record.run();
                }
            });
        } else {
            record.run();
        }
    }
}
