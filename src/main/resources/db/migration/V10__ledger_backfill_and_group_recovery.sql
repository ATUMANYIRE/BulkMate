-- V10: (1) bring pre-ledger money movements into the ledger, (2) group payment recovery state.
-- Forward-only. Nothing existing is modified except new nullable / defaulted columns on buying_groups.

-- ---------------------------------------------------------------------------------------------------------------------
-- 1. Backfill. Receipts for every captured payment and refund postings for every completed refund that existed before the ledger.
--    Same idempotency keys as the application ('receipt:{tx}', 'refund:{id}'), so the application can never double-post them.
--    Rows whose currency is unknown to `currencies`, or whose amount has more decimals than the currency allows, are skipped and left for
--    the reconciliation job to report as discrepancies: they are never rounded silently.
--    Purchase recognition is NOT backfilled: it needs the confirmed supplier cost at the time, which was not recorded in ledger form.
-- ---------------------------------------------------------------------------------------------------------------------
WITH src AS (
    SELECT t.id AS tx_id, t.amount, t.currency, t.provider_code, t.provider_transaction_id, t.simulated, t.created_at, i.group_id, i.user_id
    FROM payment_transactions t
    JOIN payment_intents i ON i.id = t.intent_id
    JOIN currencies c ON c.code = t.currency
    WHERE t.status IN ('SUCCEEDED', 'REJECTED') AND t.amount = round(t.amount, c.minor_units)
      AND NOT EXISTS (SELECT 1 FROM ledger_journals j WHERE j.idempotency_key = 'receipt:' || t.id)
), jr AS (
    INSERT INTO ledger_journals (id, reference, kind, currency, group_id, user_id, payment_transaction_id, provider_code, provider_transaction_id,
                                 source_event, idempotency_key, description, simulated, posted_at)
    SELECT gen_random_uuid(), 'RCPT-' || tx_id, 'PAYMENT_RECEIPT', currency, group_id, user_id, tx_id, provider_code, provider_transaction_id,
           'BACKFILL_V10', 'receipt:' || tx_id, 'Payment captured by ' || provider_code || ' (backfilled)', simulated, created_at
    FROM src
    RETURNING id, payment_transaction_id, currency, group_id, user_id, provider_transaction_id
)
INSERT INTO ledger_entries (id, journal_id, line, account_code, direction, amount, currency, group_id, user_id, payment_transaction_id, provider_transaction_id)
SELECT gen_random_uuid(), jr.id, l.line, l.account, l.dir, s.amount, jr.currency, jr.group_id, jr.user_id, jr.payment_transaction_id, jr.provider_transaction_id
FROM jr JOIN src s ON s.tx_id = jr.payment_transaction_id
CROSS JOIN (VALUES (1, 'PROVIDER_CLEARING', 'D'), (2, 'CUSTOMER_FUNDS', 'C')) AS l(line, account, dir);

WITH src AS (
    SELECT r.id AS refund_id, r.amount, r.currency, r.reason, r.simulated, r.created_at, r.transaction_id, t.provider_code, t.provider_transaction_id, i.group_id, i.user_id
    FROM refunds r
    JOIN payment_transactions t ON t.id = r.transaction_id
    JOIN payment_intents i ON i.id = r.intent_id
    JOIN currencies c ON c.code = r.currency
    WHERE r.status = 'SUCCEEDED' AND r.amount = round(r.amount, c.minor_units)
      AND NOT EXISTS (SELECT 1 FROM ledger_journals j WHERE j.idempotency_key = 'refund:' || r.id)
), jr AS (
    INSERT INTO ledger_journals (id, reference, kind, currency, group_id, user_id, payment_transaction_id, refund_id, provider_code, provider_transaction_id,
                                 source_event, idempotency_key, description, simulated, posted_at)
    SELECT gen_random_uuid(), 'RFND-' || refund_id, 'PAYMENT_REFUND', currency, group_id, user_id, transaction_id, refund_id, provider_code, provider_transaction_id,
           'BACKFILL_V10', 'refund:' || refund_id, 'Refund (' || reason || ', backfilled)', simulated, created_at
    FROM src
    RETURNING id, refund_id, currency, group_id, user_id, payment_transaction_id, provider_transaction_id
)
INSERT INTO ledger_entries (id, journal_id, line, account_code, direction, amount, currency, group_id, user_id, payment_transaction_id, provider_transaction_id)
SELECT gen_random_uuid(), jr.id, l.line, l.account, l.dir, s.amount, jr.currency, jr.group_id, jr.user_id, jr.payment_transaction_id, jr.provider_transaction_id
FROM jr JOIN src s ON s.refund_id = jr.refund_id
CROSS JOIN (VALUES (1, 'CUSTOMER_FUNDS', 'D'), (2, 'PROVIDER_CLEARING', 'C')) AS l(line, account, dir);

-- ---------------------------------------------------------------------------------------------------------------------
-- 2. Group payment recovery. The group STATUS machine is unchanged (still PAYMENT_PENDING while recovering); these columns say what the
--    recovery is doing. The policy itself is platform configuration (bulkmate.payments.recovery.policy), not per group.
-- ---------------------------------------------------------------------------------------------------------------------
ALTER TABLE buying_groups
    ADD COLUMN payment_extensions  INT NOT NULL DEFAULT 0 CHECK (payment_extensions >= 0),
    ADD COLUMN recovery_state      VARCHAR(20) CHECK (recovery_state IN ('WAITING', 'AWAITING_CONSENT')),
    ADD COLUMN recovery_deadline   TIMESTAMPTZ;

-- One row per remaining participant whose agreed amount a SHRINK would change. The agreed amount on the commitment is not touched
-- until every row is ACCEPTED; any DECLINED row or an expired consent window ends the recovery as ALL_OR_REFUND.
CREATE TABLE group_repricing_proposals (
    id             UUID PRIMARY KEY,
    group_id       UUID           NOT NULL REFERENCES buying_groups (id),
    commitment_id  UUID           NOT NULL REFERENCES commitments (id),
    user_id        UUID           NOT NULL REFERENCES users (id),
    old_total      NUMERIC(19, 4) NOT NULL,
    new_total      NUMERIC(19, 4) NOT NULL,
    new_unit_price NUMERIC(19, 4) NOT NULL,
    new_goods      NUMERIC(19, 4) NOT NULL,
    new_shared     NUMERIC(19, 4) NOT NULL,
    new_fee        NUMERIC(19, 4) NOT NULL,
    currency       VARCHAR(3)     NOT NULL,
    status         VARCHAR(10)    NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED')),
    responded_at   TIMESTAMPTZ,
    created_at     TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_repricing UNIQUE (group_id, commitment_id),
    CONSTRAINT ck_repricing_decrease CHECK (new_total <= old_total)     -- no second charge: a proposal can only keep or lower the amount
);
CREATE INDEX ix_repricing_user ON group_repricing_proposals (user_id, status);
