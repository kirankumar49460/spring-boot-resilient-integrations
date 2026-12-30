package com.example.resilience.payment.persistence;

import com.example.resilience.payment.domain.PaymentNotFoundException;
import com.example.resilience.payment.domain.PaymentStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Gauge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class ReconciliationPersistenceWriter {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReconciliationPersistenceWriter.class);
    private final ReconciliationAttemptRepository attemptRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentStateHistoryRepository historyRepository;
    private final MeterRegistry meterRegistry;
    private final Duration reconciliationInitialDelay;

    public ReconciliationPersistenceWriter(
            ReconciliationAttemptRepository attemptRepository,
            PaymentRepository paymentRepository,
            PaymentStateHistoryRepository historyRepository,
            MeterRegistry meterRegistry,
            @Value("${payment.reconciliation.initial-delay:2s}") Duration reconciliationInitialDelay) {
        this.attemptRepository = attemptRepository;
        this.paymentRepository = paymentRepository;
        this.historyRepository = historyRepository;
        this.meterRegistry = meterRegistry;
        this.reconciliationInitialDelay = reconciliationInitialDelay;
        Gauge.builder("payment.reconciliation.manual.pending", attemptRepository,
                        ReconciliationAttemptRepository::countPendingManualInvestigations)
                .description("Unknown payments awaiting manual reconciliation")
                .register(meterRegistry);
    }

    @Transactional
    public int recoverStaleProcessingPayments(Instant staleBefore, int batchSize) {
        List<PaymentEntity> stalePayments = paymentRepository.lockStaleProcessingPayments(staleBefore, batchSize);
        for (PaymentEntity payment : stalePayments) {
            PaymentStatus previousStatus = payment.getStatus();
            payment.transitionTo(PaymentStatus.UNKNOWN);
            PaymentEntity savedPayment = paymentRepository.saveAndFlush(payment);
            Instant recoveredAt = savedPayment.getUpdatedAt();
            historyRepository.saveAndFlush(new PaymentStateHistoryEntity(
                    UUID.randomUUID(),
                    savedPayment.getId(),
                    previousStatus,
                    PaymentStatus.UNKNOWN,
                    "STALE_PROCESSING_RECOVERED",
                    recoveredAt));
            attemptRepository.saveAndFlush(new ReconciliationAttemptEntity(
                    UUID.randomUUID(),
                    savedPayment.getId(),
                    1,
                    recoveredAt.plus(reconciliationInitialDelay)));
            recordStatusMetricAfterCommit(PaymentStatus.UNKNOWN);
        }
        return stalePayments.size();
    }

    @Transactional
    public List<ReconciliationWorkItem> claimDueAttempts(
            Instant now,
            Duration leaseDuration,
            int maxAttempts,
            int batchSize) {
        return claimDueAttempts(now, now, leaseDuration, maxAttempts, batchSize);
    }

    @Transactional
    public List<ReconciliationWorkItem> claimDueAttempts(
            Instant dueBefore,
            Instant now,
            Duration leaseDuration,
            int maxAttempts,
            int batchSize) {
        List<ReconciliationWorkItem> workItems = new ArrayList<>();
        for (ReconciliationAttemptEntity attempt : attemptRepository.lockDueAttempts(dueBefore, batchSize)) {
            PaymentEntity payment = paymentRepository.findById(attempt.getPaymentId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Reconciliation attempt references a missing payment"));
            if (payment.getStatus() != PaymentStatus.UNKNOWN) {
                attempt.complete(now, "PAYMENT_ALREADY_RESOLVED", null);
                continue;
            }
            boolean reclaim = attempt.getStatus() == ReconciliationAttemptStatus.IN_PROGRESS;
            if (reclaim && attempt.getAttemptNumber() >= maxAttempts) {
                markManual(attempt, now, "ATTEMPTS_EXHAUSTED", "RECONCILIATION_LEASE_EXPIRED");
                continue;
            }
            if (attempt.getAttemptNumber() > maxAttempts) {
                markManual(attempt, now, "ATTEMPTS_EXHAUSTED", "RECONCILIATION_ATTEMPTS_EXHAUSTED");
                continue;
            }

            UUID claimToken = UUID.randomUUID();
            attempt.claim(now, now.plus(leaseDuration), claimToken, reclaim);
            workItems.add(new ReconciliationWorkItem(
                    attempt.getId(),
                    payment.getId(),
                    payment.getPaymentId(),
                    payment.getTransactionReference(),
                    attempt.getAttemptNumber(),
                    claimToken));
        }
        return workItems;
    }

    @Transactional
    public boolean recordResolution(
            ReconciliationWorkItem workItem,
            PaymentStatus status,
            String providerTransactionId,
            String failureCode,
            String outcome) {
        Optional<ReconciliationAttemptEntity> claimedAttempt = findClaimedAttempt(workItem);
        if (claimedAttempt.isEmpty()) {
            return false;
        }
        ReconciliationAttemptEntity attempt = claimedAttempt.get();
        PaymentEntity payment = paymentRepository.findById(workItem.paymentInternalId())
                .orElseThrow(() -> new PaymentNotFoundException(workItem.paymentId()));
        Instant now = Instant.now();
        if (payment.getStatus() != PaymentStatus.UNKNOWN) {
            attempt.complete(now, "PAYMENT_ALREADY_RESOLVED", null);
            return false;
        }

        PaymentStatus previousStatus = payment.getStatus();
        payment.transitionTo(status, providerTransactionId, failureCode);
        PaymentEntity savedPayment = paymentRepository.saveAndFlush(payment);
        historyRepository.saveAndFlush(new PaymentStateHistoryEntity(
                UUID.randomUUID(),
                savedPayment.getId(),
                previousStatus,
                status,
                "PROVIDER_RECONCILIATION_" + status.name(),
                savedPayment.getUpdatedAt()));
        attempt.complete(now, outcome, null);
        recordStatusMetricAfterCommit(status);
        return true;
    }

    @Transactional
    public boolean scheduleRetry(
            ReconciliationWorkItem workItem,
            Instant nextAttemptAt,
            int maxAttempts,
            String outcome,
            String errorCode) {
        Optional<ReconciliationAttemptEntity> claimedAttempt = findClaimedAttempt(workItem);
        if (claimedAttempt.isEmpty()) {
            return false;
        }
        ReconciliationAttemptEntity attempt = claimedAttempt.get();
        Instant now = Instant.now();
        PaymentEntity payment = paymentRepository.findById(workItem.paymentInternalId())
                .orElseThrow(() -> new PaymentNotFoundException(workItem.paymentId()));
        if (payment.getStatus() != PaymentStatus.UNKNOWN) {
            attempt.complete(now, "PAYMENT_ALREADY_RESOLVED", null);
            return false;
        }
        if (attempt.getAttemptNumber() >= maxAttempts) {
            markManual(attempt, now, "ATTEMPTS_EXHAUSTED", errorCode);
            return false;
        }
        attempt.complete(now, outcome, errorCode);
        attemptRepository.flush();
        attemptRepository.saveAndFlush(new ReconciliationAttemptEntity(
                UUID.randomUUID(),
                attempt.getPaymentId(),
                attempt.getAttemptNumber() + 1,
                nextAttemptAt));
        return true;
    }

    @Transactional
    public boolean requireManualInvestigation(
            ReconciliationWorkItem workItem,
            String outcome,
            String errorCode) {
        Optional<ReconciliationAttemptEntity> claimedAttempt = findClaimedAttempt(workItem);
        if (claimedAttempt.isEmpty()) {
            return false;
        }
        ReconciliationAttemptEntity attempt = claimedAttempt.get();
        PaymentEntity payment = paymentRepository.findById(workItem.paymentInternalId())
                .orElseThrow(() -> new PaymentNotFoundException(workItem.paymentId()));
        if (payment.getStatus() != PaymentStatus.UNKNOWN) {
            attempt.complete(Instant.now(), "PAYMENT_ALREADY_RESOLVED", null);
            return false;
        }
        markManual(attempt, Instant.now(), outcome, errorCode);
        return true;
    }

    private void markManual(ReconciliationAttemptEntity attempt, Instant now, String outcome, String errorCode) {
        attempt.requireManualInvestigation(now, outcome, errorCode);
        UUID attemptId = attempt.getId();
        UUID paymentId = attempt.getPaymentId();
        int attemptNumber = attempt.getAttemptNumber();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if ("ATTEMPTS_EXHAUSTED".equals(outcome)) {
                    meterRegistry.counter("payment.reconciliation.exhausted").increment();
                }
                LOGGER.atWarn()
                        .addKeyValue("payment_internal_id", paymentId)
                        .addKeyValue("reconciliation_attempt_id", attemptId)
                        .addKeyValue("attempt_number", attemptNumber)
                        .addKeyValue("reason", outcome)
                        .addKeyValue("error_code", errorCode)
                        .log("Payment requires manual reconciliation");
            }
        });
    }

    private Optional<ReconciliationAttemptEntity> findClaimedAttempt(ReconciliationWorkItem workItem) {
        ReconciliationAttemptEntity attempt = attemptRepository.lockById(workItem.attemptId())
                .orElseThrow(() -> new IllegalStateException("Reconciliation attempt no longer exists"));
        return attempt.isClaimedBy(workItem.claimToken())
                && attempt.getLeaseExpiresAt() != null
                && attempt.getLeaseExpiresAt().isAfter(Instant.now())
                ? Optional.of(attempt) : Optional.empty();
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
