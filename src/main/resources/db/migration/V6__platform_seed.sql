-- Notifications, audit, idempotency, settings, reference data ---------------------------
CREATE TABLE notifications (
    id         UUID PRIMARY KEY,
    user_id    UUID         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    type       VARCHAR(48)  NOT NULL,
    title      VARCHAR(200) NOT NULL,
    body       VARCHAR(1000),
    data       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    dedupe_key VARCHAR(160) NOT NULL,
    read_at    TIMESTAMPTZ,
    version    BIGINT       NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_notification_dedupe UNIQUE (user_id, dedupe_key)
);
CREATE INDEX ix_notifications_user ON notifications (user_id, created_at DESC);

CREATE TABLE audit_logs (
    id          UUID PRIMARY KEY,
    actor_id    UUID,
    action      VARCHAR(80)  NOT NULL,
    entity_type VARCHAR(48),
    entity_id   VARCHAR(64),
    details     JSONB        NOT NULL DEFAULT '{}'::jsonb,
    ip_address  VARCHAR(45),
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_audit_entity ON audit_logs (entity_type, entity_id, created_at DESC);
CREATE INDEX ix_audit_actor ON audit_logs (actor_id, created_at DESC);

CREATE TABLE idempotency_records (
    id              UUID PRIMARY KEY,
    user_id         UUID         NOT NULL,
    idem_key        VARCHAR(100) NOT NULL,
    endpoint        VARCHAR(120) NOT NULL,
    request_hash    VARCHAR(64)     NOT NULL,
    response_status INT,
    response_body   TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_idempotency UNIQUE (user_id, endpoint, idem_key)
);

CREATE TABLE platform_settings (
    key         VARCHAR(100) PRIMARY KEY,
    value       VARCHAR(500) NOT NULL,
    description VARCHAR(300),
    updated_by  UUID,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO platform_settings (key, value, description) VALUES
    ('platform.fee.percent', '3.00', 'Platform fee as a percentage of each participant''s goods total'),
    ('platform.fee.fixed', '0.00', 'Fixed platform fee per participant, in the group currency'),
    ('pricing.require_supplier_quote', 'false', 'If true a group cannot lock until a supplier quote was accepted'),
    ('groups.default_payment_window_hours', '48', 'Default payment window after a group locks'),
    ('groups.max_duration_days', '90', 'Longest allowed time between group start and deadline'),
    ('payments.reconcile_after_minutes', '15', 'Age after which pending payment state is reconciled with the provider');

INSERT INTO ecommerce_providers (code, display_name, integration_mode, requires_credentials, enabled, notes) VALUES
    ('GENERIC', 'Generic web page', 'PUBLIC_PAGE', FALSE, TRUE, 'JSON-LD, Open Graph, HTML metadata. Works for any store that publishes structured data.'),
    ('SHOPIFY', 'Shopify storefront', 'PUBLIC_API', FALSE, TRUE, 'Uses the public storefront /products/<handle>.js endpoint when the store exposes it.'),
    ('WOOCOMMERCE', 'WooCommerce', 'PUBLIC_API', FALSE, TRUE, 'Uses the public WooCommerce Store API (wc/store/v1) when exposed.'),
    ('MAGENTO', 'Magento / Adobe Commerce', 'PUBLIC_PAGE', TRUE, TRUE, 'Public page structured data + configurable-product config. Catalog REST API needs an integration token (not configured).'),
    ('BIGCOMMERCE', 'BigCommerce', 'PUBLIC_PAGE', TRUE, TRUE, 'Public page structured data. Storefront/Catalog API needs credentials (not configured).');

INSERT INTO categories (id, name, slug, version) VALUES
    ('00000000-0000-0000-0000-00000000c001', 'Groceries & Staples', 'groceries', 0),
    ('00000000-0000-0000-0000-00000000c002', 'Household & Cleaning', 'household', 0),
    ('00000000-0000-0000-0000-00000000c003', 'Personal Care', 'personal-care', 0),
    ('00000000-0000-0000-0000-00000000c004', 'Electronics', 'electronics', 0),
    ('00000000-0000-0000-0000-00000000c005', 'Office & School Supplies', 'office-school', 0),
    ('00000000-0000-0000-0000-00000000c006', 'Baby & Kids', 'baby-kids', 0),
    ('00000000-0000-0000-0000-00000000c007', 'Hardware & Tools', 'hardware', 0),
    ('00000000-0000-0000-0000-00000000c008', 'Other', 'other', 0);
