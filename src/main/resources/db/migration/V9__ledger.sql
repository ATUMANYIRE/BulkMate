-- Financial ledger (BHM-1): immutable double-entry journals, settlements, reconciliation discrepancies.
-- Corrections are NEW compensating journals; rows here can never be updated or deleted (enforced by triggers below).

-- Currencies and their minor-unit precision. RWF has no minor unit: 1 RWF is the smallest amount.
CREATE TABLE currencies (
    code        VARCHAR(3) PRIMARY KEY,
    minor_units INT         NOT NULL CHECK (minor_units BETWEEN 0 AND 4),
    name        VARCHAR(60) NOT NULL
);
INSERT INTO currencies (code, minor_units, name) VALUES
    ('USD', 2, 'US dollar'), ('EUR', 2, 'Euro'), ('GBP', 2, 'Pound sterling'), ('RWF', 0, 'Rwandan franc'),
    ('KES', 2, 'Kenyan shilling'), ('UGX', 0, 'Ugandan shilling'), ('TZS', 2, 'Tanzanian shilling'), ('NGN', 2, 'Nigerian naira'),
    ('GHS', 2, 'Ghanaian cedi'), ('ZAR', 2, 'South African rand'), ('CAD', 2, 'Canadian dollar'), ('AUD', 2, 'Australian dollar'),
    ('INR', 2, 'Indian rupee'), ('XOF', 0, 'CFA franc BCEAO'), ('XAF', 0, 'CFA franc BEAC'), ('BIF', 0, 'Burundian franc');

CREATE TABLE ledger_accounts (
    code        VARCHAR(40) PRIMARY KEY,
    name        VARCHAR(100) NOT NULL,
    type        VARCHAR(12)  NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'REVENUE', 'EXPENSE', 'EQUITY')),
    description VARCHAR(300)
);
INSERT INTO ledger_accounts (code, name, type, description) VALUES
    ('PROVIDER_CLEARING', 'Provider clearing', 'ASSET', 'Money collected by payment providers that has not yet been settled to the platform. Collected is not available.'),
    ('PLATFORM_BANK', 'Platform settled funds', 'ASSET', 'Settled funds available to the platform.'),
    ('CUSTOMER_FUNDS', 'Customer funds held', 'LIABILITY', 'Money held for participants until the purchase is recognised or the money is refunded.'),
    ('SUPPLIER_PAYABLE', 'Supplier payable', 'LIABILITY', 'Confirmed amounts owed to suppliers for goods actually purchased.'),
    ('SHARED_COSTS_PAYABLE', 'Shared and delivery costs payable', 'LIABILITY', 'Delivery/logistics charges collected from participants and owed onward.'),
    ('PLATFORM_FEE_REVENUE', 'Platform fee revenue', 'REVENUE', 'Platform fees on purchases that went ahead.'),
    ('PROVIDER_FEES', 'Payment provider fees', 'EXPENSE', 'Fees withheld by providers, as reported on their settlement statements.'),
    ('PROCUREMENT_VARIANCE', 'Procurement variance', 'EQUITY', 'Difference between goods charged to participants and confirmed supplier cost; awaiting a policy decision.'),
    ('RECONCILIATION_ADJUSTMENT', 'Reconciliation adjustments', 'EQUITY', 'Corrections raised while resolving reconciliation discrepancies.');

CREATE TABLE ledger_journals (
    id                      UUID PRIMARY KEY,
    reference               VARCHAR(120) NOT NULL UNIQUE,                     -- the transaction reference an auditor can quote
    kind                    VARCHAR(24)  NOT NULL CHECK (kind IN ('PAYMENT_RECEIPT', 'PAYMENT_REFUND', 'PAYMENT_REVERSAL', 'PURCHASE_RECOGNITION', 'SETTLEMENT', 'ADJUSTMENT', 'REVERSAL')),
    currency                VARCHAR(3)   NOT NULL REFERENCES currencies (code),
    group_id                UUID REFERENCES buying_groups (id),
    user_id                 UUID REFERENCES users (id),
    payment_transaction_id  UUID REFERENCES payment_transactions (id),
    refund_id               UUID REFERENCES refunds (id),
    provider_code           VARCHAR(32),
    provider_transaction_id VARCHAR(128),
    source_event            VARCHAR(160) NOT NULL,                             -- what caused the posting (webhook event, outbox event, admin action)
    idempotency_key         VARCHAR(160) NOT NULL UNIQUE,                      -- the same business fact can be posted only once
    reverses_journal_id     UUID UNIQUE REFERENCES ledger_journals (id),       -- a journal can be compensated at most once
    description             VARCHAR(300),
    simulated               BOOLEAN      NOT NULL,                             -- simulated money is never presented as real
    correlation_id          VARCHAR(64),
    posted_at               TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_journals_group ON ledger_journals (group_id, posted_at);
CREATE INDEX ix_journals_tx ON ledger_journals (payment_transaction_id);
CREATE INDEX ix_journals_refund ON ledger_journals (refund_id);

CREATE TABLE ledger_entries (
    id                      UUID PRIMARY KEY,
    journal_id              UUID           NOT NULL REFERENCES ledger_journals (id),
    line                    INT            NOT NULL CHECK (line >= 1),
    account_code            VARCHAR(40)    NOT NULL REFERENCES ledger_accounts (code),
    direction               CHAR(1)        NOT NULL CHECK (direction IN ('D', 'C')),
    amount                  NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    currency                VARCHAR(3)     NOT NULL REFERENCES currencies (code),
    group_id                UUID,
    user_id                 UUID,
    payment_transaction_id  UUID,
    provider_transaction_id VARCHAR(128),
    CONSTRAINT uq_entry_line UNIQUE (journal_id, line)
);
CREATE INDEX ix_entries_account ON ledger_entries (account_code, currency);
CREATE INDEX ix_entries_group ON ledger_entries (group_id);

-- An entry must use its journal's currency and must not carry more decimals than the currency has (RWF: whole francs only).
CREATE FUNCTION ledger_entry_check() RETURNS trigger AS $$
DECLARE
    jcur  VARCHAR(3);
    minor INT;
BEGIN
    SELECT currency INTO jcur FROM ledger_journals WHERE id = NEW.journal_id;
    IF jcur IS NULL OR jcur <> NEW.currency THEN
        RAISE EXCEPTION 'ledger entry currency % does not match its journal (%)', NEW.currency, jcur USING ERRCODE = '23514';
    END IF;
    SELECT minor_units INTO minor FROM currencies WHERE code = NEW.currency;
    IF NEW.amount <> round(NEW.amount, minor) THEN
        RAISE EXCEPTION 'amount % has more decimals than % allows (%)', NEW.amount, NEW.currency, minor USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_ledger_entry_check BEFORE INSERT ON ledger_entries FOR EACH ROW EXECUTE FUNCTION ledger_entry_check();

-- Every journal must balance (debits = credits) and have at least two entries, checked when the transaction commits.
CREATE FUNCTION ledger_journal_balanced() RETURNS trigger AS $$
DECLARE
    jid    UUID;
    debit  NUMERIC;
    credit NUMERIC;
    n      INT;
BEGIN
    IF TG_TABLE_NAME = 'ledger_journals' THEN
        jid := NEW.id;
    ELSE
        jid := NEW.journal_id;
    END IF;
    SELECT COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0), COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0), COUNT(*)
        INTO debit, credit, n FROM ledger_entries WHERE journal_id = jid;
    IF n < 2 OR debit <> credit THEN
        RAISE EXCEPTION 'ledger journal % is unbalanced (debits %, credits %, entries %)', jid, debit, credit, n USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE CONSTRAINT TRIGGER trg_journal_balanced_entries AFTER INSERT ON ledger_entries DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_journal_balanced();
CREATE CONSTRAINT TRIGGER trg_journal_balanced_journals AFTER INSERT ON ledger_journals DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_journal_balanced();

-- Immutability: history is never edited or removed. Mistakes are fixed with a compensating journal.
CREATE FUNCTION ledger_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'ledger rows are immutable (% on %); post a compensating journal instead', TG_OP, TG_TABLE_NAME USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_entries_immutable BEFORE UPDATE OR DELETE ON ledger_entries FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
CREATE TRIGGER trg_journals_immutable BEFORE UPDATE OR DELETE ON ledger_journals FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
CREATE TRIGGER trg_entries_no_truncate BEFORE TRUNCATE ON ledger_entries FOR EACH STATEMENT EXECUTE FUNCTION ledger_immutable();
CREATE TRIGGER trg_journals_no_truncate BEFORE TRUNCATE ON ledger_journals FOR EACH STATEMENT EXECUTE FUNCTION ledger_immutable();

-- Provider settlements as reported by the provider's statement (amounts are inputs, never computed from assumed fees or timelines).
CREATE TABLE settlements (
    id                 UUID PRIMARY KEY,
    provider_code      VARCHAR(32)    NOT NULL,
    currency           VARCHAR(3)     NOT NULL REFERENCES currencies (code),
    gross_amount       NUMERIC(19, 4) NOT NULL CHECK (gross_amount > 0),
    fee_amount         NUMERIC(19, 4) NOT NULL DEFAULT 0 CHECK (fee_amount >= 0),
    net_amount         NUMERIC(19, 4) NOT NULL CHECK (net_amount > 0),
    provider_reference VARCHAR(128)   NOT NULL,
    settled_on         DATE           NOT NULL,
    simulated          BOOLEAN        NOT NULL,
    journal_id         UUID           NOT NULL REFERENCES ledger_journals (id),
    recorded_by        UUID,
    created_at         TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT ck_settlement_net CHECK (net_amount = gross_amount - fee_amount),
    CONSTRAINT uq_settlement UNIQUE (provider_code, provider_reference)
);

-- Disagreements between our records, the provider and the ledger. Opened by reconciliation, resolved by a person; never auto-"fixed".
CREATE TABLE reconciliation_discrepancies (
    id                    UUID PRIMARY KEY,
    kind                  VARCHAR(40)  NOT NULL CHECK (kind IN ('PROVIDER_PAID_INTERNAL_UNPAID', 'PROVIDER_FAILED_INTERNAL_PAID', 'PROVIDER_UNKNOWN_INTERNAL_PAID',
        'AMOUNT_MISMATCH', 'CURRENCY_MISMATCH', 'REFUND_STUCK', 'REFUND_FAILED', 'LEDGER_MISSING_RECEIPT', 'LEDGER_MISSING_REFUND',
        'LEDGER_MISSING_RECOGNITION', 'SUPPLIER_OBLIGATION_MISMATCH', 'LEDGER_IMBALANCE', 'UNMATCHED_PROVIDER_EVENT')),
    severity              VARCHAR(8)   NOT NULL CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH')),
    status                VARCHAR(12)  NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'ACKNOWLEDGED', 'RESOLVED')),
    dedupe_key            VARCHAR(200) NOT NULL UNIQUE,                         -- the same finding is recorded once while it stands
    intent_id             UUID,
    transaction_id        UUID,
    refund_id             UUID,
    group_id              UUID,
    provider_code         VARCHAR(32),
    provider_reference    VARCHAR(128),
    expected_amount       NUMERIC(19, 4),
    actual_amount         NUMERIC(19, 4),
    currency              VARCHAR(3),
    detail                VARCHAR(400),
    detected_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_at           TIMESTAMPTZ,
    resolved_by           UUID,
    resolution            VARCHAR(400),
    resolution_journal_id UUID REFERENCES ledger_journals (id),
    correlation_id        VARCHAR(64)
);
CREATE INDEX ix_discrepancy_status ON reconciliation_discrepancies (status, detected_at DESC);
CREATE INDEX ix_discrepancy_group ON reconciliation_discrepancies (group_id);

INSERT INTO platform_settings (key, value, description) VALUES
    ('payments.max_attempts', '5', 'Maximum payment attempts a participant may start for one payment request'),
    ('payments.refund_stuck_minutes', '60', 'A refund still pending after this long is reported as a reconciliation discrepancy');
