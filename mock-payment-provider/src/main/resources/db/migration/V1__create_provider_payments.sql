CREATE SCHEMA IF NOT EXISTS mock_provider;

CREATE TABLE mock_provider.provider_payments
(
    id                       UUID           PRIMARY KEY,
    merchant_id              VARCHAR(120)   NOT NULL,
    idempotency_key          VARCHAR(255)   NOT NULL,
    request_fingerprint      VARCHAR(64)    NOT NULL,
    transaction_reference    VARCHAR(120)   NOT NULL,
    order_id                 VARCHAR(120)   NOT NULL,
    amount                   NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    currency                 VARCHAR(3)     NOT NULL,
    status                   VARCHAR(20)    NOT NULL CHECK (status IN ('SUCCESS', 'FAILED')),
    provider_transaction_id  VARCHAR(120)   NOT NULL,
    failure_code             VARCHAR(80),
    created_at               TIMESTAMPTZ    NOT NULL,
    version                  BIGINT         NOT NULL DEFAULT 0,
    CONSTRAINT uq_provider_merchant_idempotency UNIQUE (merchant_id, idempotency_key),
    CONSTRAINT uq_provider_transaction_reference UNIQUE (transaction_reference)
);

CREATE INDEX idx_provider_payments_created_at
    ON mock_provider.provider_payments (created_at);
