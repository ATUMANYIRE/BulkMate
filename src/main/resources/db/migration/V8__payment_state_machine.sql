-- Payment state machine, attempts, async refunds (BHM-1). Forward-only; V4 is untouched.
--
-- Compatibility: REQUIRES_PAYMENT is kept as an accepted legacy value so an older application instance can still write it during a
-- rolling deploy; this release maps every existing row to PENDING and never writes the old name.
ALTER TABLE payment_intents DROP CONSTRAINT payment_intents_status_check;
ALTER TABLE payment_intents ADD CONSTRAINT payment_intents_status_check CHECK (status IN (
    'CREATED', 'PENDING', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'EXPIRED', 'REJECTED', 'CANCELLED',
    'REFUND_PENDING', 'PARTIALLY_REFUNDED', 'REFUNDED', 'REQUIRES_REVIEW', 'REQUIRES_PAYMENT'));
UPDATE payment_intents SET status = 'PENDING' WHERE status = 'REQUIRES_PAYMENT';

ALTER TABLE payment_intents
    ADD COLUMN attempt          INT         NOT NULL DEFAULT 1 CHECK (attempt >= 1),
    ADD COLUMN initiated_at     TIMESTAMPTZ,
    ADD COLUMN payer_msisdn     VARCHAR(20),          -- E.164, set by the participant when they choose how to pay
    ADD COLUMN payer_network    VARCHAR(24);
UPDATE payment_intents SET initiated_at = created_at WHERE provider_reference IS NOT NULL;

-- Every state change of an intent, who/what caused it. Append-only.
CREATE TABLE payment_status_history (
    id             UUID PRIMARY KEY,
    intent_id      UUID         NOT NULL REFERENCES payment_intents (id),
    from_status    VARCHAR(20),
    to_status      VARCHAR(20)  NOT NULL,
    reason         VARCHAR(80)  NOT NULL,
    actor_id       UUID,
    correlation_id VARCHAR(64),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_pay_hist_intent ON payment_status_history (intent_id, created_at);

-- One row per collection request sent to a provider. A retry after a failure is a NEW attempt with its own merchant reference, so a
-- late callback for an old attempt can still be mapped to its intent.
CREATE TABLE payment_attempts (
    id                 UUID PRIMARY KEY,
    intent_id          UUID         NOT NULL REFERENCES payment_intents (id),
    attempt            INT          NOT NULL CHECK (attempt >= 1),
    merchant_reference VARCHAR(120) NOT NULL UNIQUE,   -- what WE send; providers echo it back
    provider_reference VARCHAR(128) UNIQUE,            -- what the provider calls it, known once it answers
    status             VARCHAR(12)  NOT NULL CHECK (status IN ('INITIATING', 'PENDING', 'SUCCEEDED', 'FAILED', 'EXPIRED')),
    failure_code       VARCHAR(64),
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_attempt UNIQUE (intent_id, attempt)
);
INSERT INTO payment_attempts (id, intent_id, attempt, merchant_reference, provider_reference, status, created_at)
    SELECT gen_random_uuid(), id, 1, idempotency_key, provider_reference,
           CASE status WHEN 'SUCCEEDED' THEN 'SUCCEEDED' WHEN 'REFUNDED' THEN 'SUCCEEDED' WHEN 'PENDING' THEN 'PENDING' ELSE 'EXPIRED' END, created_at
    FROM payment_intents;

-- Refunds are issued asynchronously: PENDING until the provider answers. Refund capacity counts PENDING and SUCCEEDED refunds.
ALTER TABLE refunds ADD COLUMN completed_at TIMESTAMPTZ;
UPDATE refunds SET completed_at = updated_at WHERE status = 'SUCCEEDED';
CREATE INDEX ix_refunds_status ON refunds (status, created_at);

-- Defence in depth: the sum of live (non-failed) refunds of one captured transaction can never exceed what was captured.
-- The transaction row is locked first so two concurrent refunds serialize.
CREATE FUNCTION enforce_refund_cap() RETURNS trigger AS $$
DECLARE
    captured NUMERIC;
    refunded NUMERIC;
BEGIN
    IF NEW.status = 'FAILED' THEN
        RETURN NEW;
    END IF;
    SELECT amount INTO captured FROM payment_transactions WHERE id = NEW.transaction_id FOR UPDATE;
    SELECT COALESCE(SUM(amount), 0) INTO refunded FROM refunds WHERE transaction_id = NEW.transaction_id AND status <> 'FAILED' AND id <> NEW.id;
    IF captured IS NULL OR refunded + NEW.amount > captured THEN
        RAISE EXCEPTION 'refund exceeds captured amount (transaction %, captured %, already refunded %, requested %)',
            NEW.transaction_id, captured, refunded, NEW.amount USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_refund_cap BEFORE INSERT OR UPDATE OF amount, status ON refunds
    FOR EACH ROW EXECUTE FUNCTION enforce_refund_cap();

-- E-mail is delivered by the outbox; this records that it happened so a redelivered event does not send twice.
ALTER TABLE notifications ADD COLUMN email_sent_at TIMESTAMPTZ;
