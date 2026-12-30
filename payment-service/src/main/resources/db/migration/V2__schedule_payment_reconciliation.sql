ALTER TABLE payment_service.reconciliation_attempts
    ALTER COLUMN started_at DROP NOT NULL,
    ADD COLUMN scheduled_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN lease_expires_at TIMESTAMPTZ,
    ADD COLUMN claim_token UUID,
    ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'COMPLETED';

ALTER TABLE payment_service.reconciliation_attempts
    ADD CONSTRAINT chk_reconciliation_status
        CHECK (status IN ('PENDING', 'IN_PROGRESS', 'COMPLETED', 'MANUAL'));

ALTER TABLE payment_service.reconciliation_attempts
    ALTER COLUMN status DROP DEFAULT;

CREATE UNIQUE INDEX uq_reconciliation_open_payment
    ON payment_service.reconciliation_attempts (payment_id)
    WHERE status IN ('PENDING', 'IN_PROGRESS');

DROP INDEX payment_service.idx_reconciliation_due;

CREATE INDEX idx_reconciliation_due
    ON payment_service.reconciliation_attempts (status, scheduled_at, lease_expires_at);

INSERT INTO payment_service.reconciliation_attempts
    (id, payment_id, attempt_number, started_at, completed_at, outcome, error_code,
     scheduled_at, lease_expires_at, claim_token, status)
SELECT gen_random_uuid(), payment.id, 1, NULL, NULL, NULL, NULL,
       now(), NULL, NULL, 'PENDING'
FROM payment_service.payments payment
WHERE payment.status = 'UNKNOWN'
  AND NOT EXISTS (
      SELECT 1
      FROM payment_service.reconciliation_attempts attempt
      WHERE attempt.payment_id = payment.id
        AND attempt.status IN ('PENDING', 'IN_PROGRESS')
  );
