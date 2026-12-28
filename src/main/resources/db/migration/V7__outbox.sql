-- Transactional outbox (BHM-1). Rows are inserted in the SAME transaction as the business change that produced them, so an
-- event exists if and only if that transaction committed. Workers claim rows with FOR UPDATE SKIP LOCKED and a lease.
CREATE TABLE outbox_events (
    id                UUID PRIMARY KEY,
    event_type        VARCHAR(60)  NOT NULL,
    aggregate_type    VARCHAR(40)  NOT NULL,
    aggregate_id      VARCHAR(64)  NOT NULL,
    payload           JSONB        NOT NULL,
    schema_version    INT          NOT NULL DEFAULT 1 CHECK (schema_version >= 1),
    -- Duplicate-event protection: a second enqueue with the same key is a no-op.
    dedupe_key        VARCHAR(200),
    status            VARCHAR(12)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'RETRY', 'DEAD_LETTER')),
    attempts          INT          NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at      TIMESTAMPTZ  NOT NULL,
    lease_expires_at  TIMESTAMPTZ,
    locked_by         VARCHAR(80),
    last_attempt_at   TIMESTAMPTZ,
    last_error        VARCHAR(40),          -- classification only, e.g. PROVIDER_TIMEOUT
    last_error_detail VARCHAR(300),         -- sanitised, never a secret or a payload
    processed_at      TIMESTAMPTZ,
    correlation_id    VARCHAR(64),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_outbox_lease CHECK (status <> 'PROCESSING' OR (lease_expires_at IS NOT NULL AND locked_by IS NOT NULL))
);
CREATE UNIQUE INDEX uq_outbox_dedupe ON outbox_events (dedupe_key) WHERE dedupe_key IS NOT NULL;
-- the two claim paths: due work, and abandoned leases
CREATE INDEX ix_outbox_due ON outbox_events (available_at, created_at) WHERE status IN ('PENDING', 'RETRY');
CREATE INDEX ix_outbox_lease ON outbox_events (lease_expires_at) WHERE status = 'PROCESSING';
CREATE INDEX ix_outbox_dead ON outbox_events (created_at) WHERE status = 'DEAD_LETTER';
CREATE INDEX ix_outbox_aggregate ON outbox_events (aggregate_type, aggregate_id);
CREATE INDEX ix_outbox_completed ON outbox_events (processed_at) WHERE status = 'COMPLETED';
