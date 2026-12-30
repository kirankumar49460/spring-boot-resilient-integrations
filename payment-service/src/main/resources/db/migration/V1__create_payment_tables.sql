CREATE SCHEMA IF NOT EXISTS payment_service;

CREATE TABLE payment_service.payments
(
    id                         UUID           PRIMARY KEY,
    payment_id                 VARCHAR(80)    NOT NULL UNIQUE,
    transaction_reference      VARCHAR(120)   NOT NULL UNIQUE,
    order_id                   VARCHAR(120)   NOT NULL,
    amount                     NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    currency                   VARCHAR(3)     NOT NULL,
    status                     VARCHAR(20)    NOT NULL
        CHECK (status IN ('CREATED', 'PROCESSING', 'SUCCESS', 'FAILED', 'UNKNOWN')),
    provider_transaction_id    VARCHAR(120),
    failure_code               VARCHAR(80),
    created_at                 TIMESTAMPTZ    NOT NULL,
    updated_at                 TIMESTAMPTZ    NOT NULL,
    version                    BIGINT         NOT NULL DEFAULT 0
);

CREATE TABLE payment_service.idempotency_records
(
    id                    UUID         PRIMARY KEY,
    client_scope          VARCHAR(120) NOT NULL,
    operation             VARCHAR(80)  NOT NULL,
    idempotency_key       VARCHAR(255) NOT NULL,
    request_fingerprint   VARCHAR(64)  NOT NULL,
    payment_internal_id   UUID         NOT NULL REFERENCES payment_service.payments (id),
    created_at            TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_payment_idempotency_scope UNIQUE (client_scope, operation, idempotency_key)
);

CREATE TABLE payment_service.payment_state_history
(
    id             UUID         PRIMARY KEY,
    payment_id     UUID         NOT NULL REFERENCES payment_service.payments (id),
    from_status    VARCHAR(20),
    to_status      VARCHAR(20)  NOT NULL,
    reason         VARCHAR(120) NOT NULL,
    changed_at     TIMESTAMPTZ  NOT NULL
);

CREATE TABLE payment_service.reconciliation_attempts
(
    id             UUID         PRIMARY KEY,
    payment_id     UUID         NOT NULL REFERENCES payment_service.payments (id),
    attempt_number INTEGER      NOT NULL CHECK (attempt_number > 0),
    started_at     TIMESTAMPTZ  NOT NULL,
    completed_at   TIMESTAMPTZ,
    outcome        VARCHAR(40),
    error_code     VARCHAR(80)
);

CREATE INDEX idx_payment_idempotency_payment
    ON payment_service.idempotency_records (payment_internal_id);
CREATE INDEX idx_payments_status_created_at
    ON payment_service.payments (status, created_at);
CREATE INDEX idx_payment_state_history_payment_time
    ON payment_service.payment_state_history (payment_id, changed_at);
CREATE INDEX idx_reconciliation_due
    ON payment_service.reconciliation_attempts (payment_id, completed_at);
