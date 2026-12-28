-- Payments: commit-then-pay. Intents only exist after a group locks. -----------------
CREATE TABLE payment_intents (
    id                 UUID PRIMARY KEY,
    commitment_id      UUID           NOT NULL UNIQUE REFERENCES commitments (id),
    group_id           UUID           NOT NULL REFERENCES buying_groups (id),
    user_id            UUID           NOT NULL REFERENCES users (id),
    provider_code      VARCHAR(32)    NOT NULL,
    provider_reference VARCHAR(128) UNIQUE,
    amount             NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    currency           VARCHAR(3)        NOT NULL,
    status             VARCHAR(20)    NOT NULL CHECK (status IN ('REQUIRES_PAYMENT', 'SUCCEEDED', 'EXPIRED', 'CANCELLED', 'REFUNDED')),
    idempotency_key    VARCHAR(100)   NOT NULL UNIQUE,
    checkout_url       TEXT,
    expires_at         TIMESTAMPTZ    NOT NULL,
    failure_count      INT            NOT NULL DEFAULT 0,
    last_failure_code  VARCHAR(64),
    simulated          BOOLEAN        NOT NULL,
    paid_at            TIMESTAMPTZ,
    version            BIGINT         NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX ix_intents_group ON payment_intents (group_id, status);
CREATE INDEX ix_intents_user ON payment_intents (user_id, created_at DESC);

CREATE TABLE payment_transactions (
    id                      UUID PRIMARY KEY,
    intent_id               UUID           NOT NULL REFERENCES payment_intents (id),
    provider_code           VARCHAR(32)    NOT NULL,
    provider_transaction_id VARCHAR(128)   NOT NULL,
    amount                  NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    currency                VARCHAR(3)        NOT NULL,
    status                  VARCHAR(12)    NOT NULL CHECK (status IN ('SUCCEEDED', 'FAILED', 'REJECTED')),
    failure_code            VARCHAR(64),
    failure_message         VARCHAR(300),
    simulated               BOOLEAN        NOT NULL,
    version                 BIGINT         NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at              TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_txn_provider UNIQUE (provider_code, provider_transaction_id)
);
CREATE INDEX ix_txn_intent ON payment_transactions (intent_id);

CREATE TABLE refunds (
    id                 UUID PRIMARY KEY,
    transaction_id     UUID           NOT NULL REFERENCES payment_transactions (id),
    intent_id          UUID           NOT NULL REFERENCES payment_intents (id),
    amount             NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    currency           VARCHAR(3)        NOT NULL,
    reason             VARCHAR(40)    NOT NULL,
    status             VARCHAR(12)    NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    provider_refund_id VARCHAR(128),
    idempotency_key    VARCHAR(120)   NOT NULL UNIQUE,
    failure_message    VARCHAR(300),
    simulated          BOOLEAN        NOT NULL,
    version            BIGINT         NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX ix_refunds_intent ON refunds (intent_id);

-- Every webhook delivery is recorded once; (provider, event id) uniqueness gives duplicate protection.
CREATE TABLE payment_webhook_events (
    id            UUID PRIMARY KEY,
    provider_code VARCHAR(32)  NOT NULL,
    event_id      VARCHAR(128) NOT NULL,
    event_type    VARCHAR(64)  NOT NULL,
    outcome       VARCHAR(40),
    received_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_webhook_event UNIQUE (provider_code, event_id)
);

-- Ledger of the SIMULATED provider only (local development). Never contains real money movements.
CREATE TABLE simulated_ledger (
    reference  VARCHAR(128) PRIMARY KEY,
    kind       VARCHAR(12)    NOT NULL CHECK (kind IN ('PAYMENT', 'REFUND')),
    parent_ref VARCHAR(128),
    amount     NUMERIC(19, 4) NOT NULL,
    currency   VARCHAR(3)        NOT NULL,
    status     VARCHAR(20)    NOT NULL,
    created_at TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ    NOT NULL DEFAULT now()
);
