-- Suppliers, quotes, groups, commitments, price tiers ----------------------------
CREATE TABLE suppliers (
    id               UUID PRIMARY KEY,
    user_id          UUID         NOT NULL UNIQUE REFERENCES users (id),
    business_name    VARCHAR(200) NOT NULL,
    contact_name     VARCHAR(100),
    contact_email    VARCHAR(254) NOT NULL,
    contact_phone    VARCHAR(32),
    country_code     VARCHAR(2),
    address_text     TEXT,
    status           VARCHAR(24)  NOT NULL DEFAULT 'PENDING_VERIFICATION' CHECK (status IN ('PENDING_VERIFICATION', 'ACTIVE', 'SUSPENDED')),
    integration_mode VARCHAR(16)  NOT NULL DEFAULT 'MANUAL' CHECK (integration_mode IN ('MANUAL', 'SIMULATED', 'API')),
    total_orders     INT          NOT NULL DEFAULT 0,
    completed_orders INT          NOT NULL DEFAULT 0,
    failed_orders    INT          NOT NULL DEFAULT 0,
    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE supplier_listings (
    id                 UUID PRIMARY KEY,
    supplier_id        UUID        NOT NULL REFERENCES suppliers (id) ON DELETE CASCADE,
    variant_id         UUID        NOT NULL REFERENCES product_variants (id),
    supplier_sku       VARCHAR(120),
    min_order_quantity INT         NOT NULL DEFAULT 1 CHECK (min_order_quantity >= 1),
    lead_time_days     INT CHECK (lead_time_days >= 0),
    active             BOOLEAN     NOT NULL DEFAULT TRUE,
    version            BIGINT      NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_supplier_listing UNIQUE (supplier_id, variant_id)
);

CREATE TABLE buying_groups (
    id                        UUID PRIMARY KEY,
    title                     VARCHAR(200)   NOT NULL,
    description               TEXT,
    variant_id                UUID           NOT NULL REFERENCES product_variants (id),
    listing_id                UUID           NOT NULL REFERENCES product_listings (id),
    organizer_id              UUID           NOT NULL REFERENCES users (id),
    status                    VARCHAR(20)    NOT NULL CHECK (status IN ('DRAFT', 'OPEN', 'TARGET_REACHED', 'LOCKED', 'PAYMENT_PENDING', 'FUNDED', 'PURCHASING', 'PURCHASED', 'DISTRIBUTING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    target_quantity           INT            NOT NULL CHECK (target_quantity > 0),
    committed_quantity        INT            NOT NULL DEFAULT 0 CHECK (committed_quantity >= 0),
    participant_count         INT            NOT NULL DEFAULT 0 CHECK (participant_count >= 0),
    min_participants          INT            NOT NULL DEFAULT 1 CHECK (min_participants >= 1),
    max_quantity              INT,
    max_quantity_per_user     INT CHECK (max_quantity_per_user IS NULL OR max_quantity_per_user >= 1),
    unit_label                VARCHAR(32)    NOT NULL DEFAULT 'unit',
    currency                  VARCHAR(3)        NOT NULL,
    retail_unit_price         NUMERIC(19, 4) CHECK (retail_unit_price IS NULL OR retail_unit_price >= 0),
    lock_policy               VARCHAR(16)    NOT NULL DEFAULT 'ON_TARGET' CHECK (lock_policy IN ('ON_TARGET', 'AT_DEADLINE')),
    starts_at                 TIMESTAMPTZ    NOT NULL,
    deadline                  TIMESTAMPTZ    NOT NULL,
    payment_window_hours      INT            NOT NULL DEFAULT 48 CHECK (payment_window_hours BETWEEN 1 AND 720),
    payment_deadline          TIMESTAMPTZ,
    fulfillment_type          VARCHAR(16)    NOT NULL CHECK (fulfillment_type IN ('DELIVERY', 'PICKUP')),
    pickup_location           TEXT,
    delivery_region           VARCHAR(200),
    country_code              VARCHAR(2),
    shared_cost_total         NUMERIC(19, 4) NOT NULL DEFAULT 0 CHECK (shared_cost_total >= 0),
    accepted_quote_id         UUID,
    supplier_id               UUID REFERENCES suppliers (id),
    final_unit_price          NUMERIC(19, 4),
    final_total               NUMERIC(19, 4),
    estimated_savings         NUMERIC(19, 4),
    quoted_savings            NUMERIC(19, 4),
    verified_savings          NUMERIC(19, 4),
    locked_at                 TIMESTAMPTZ,
    funded_at                 TIMESTAMPTZ,
    completed_at              TIMESTAMPTZ,
    failure_reason            VARCHAR(200),
    version                   BIGINT         NOT NULL DEFAULT 0,
    created_at                TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at                TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT ck_group_deadline CHECK (deadline > starts_at),
    CONSTRAINT ck_group_max_qty CHECK (max_quantity IS NULL OR max_quantity >= target_quantity),
    CONSTRAINT ck_pickup_location CHECK (fulfillment_type <> 'PICKUP' OR pickup_location IS NOT NULL)
);
CREATE INDEX ix_groups_status_deadline ON buying_groups (status, deadline);
CREATE INDEX ix_groups_payment_deadline ON buying_groups (payment_deadline) WHERE status = 'PAYMENT_PENDING';
CREATE INDEX ix_groups_variant ON buying_groups (variant_id);
CREATE INDEX ix_groups_organizer ON buying_groups (organizer_id);

CREATE TABLE supplier_quotes (
    id                 UUID PRIMARY KEY,
    supplier_id        UUID           NOT NULL REFERENCES suppliers (id),
    variant_id         UUID           NOT NULL REFERENCES product_variants (id),
    group_id           UUID REFERENCES buying_groups (id),
    currency           VARCHAR(3)        NOT NULL,
    min_order_quantity INT            NOT NULL DEFAULT 1 CHECK (min_order_quantity >= 1),
    shared_cost        NUMERIC(19, 4) NOT NULL DEFAULT 0 CHECK (shared_cost >= 0),
    lead_time_days     INT CHECK (lead_time_days >= 0),
    valid_until        TIMESTAMPTZ    NOT NULL,
    status             VARCHAR(16)    NOT NULL DEFAULT 'SUBMITTED' CHECK (status IN ('SUBMITTED', 'ACCEPTED', 'REJECTED', 'EXPIRED', 'WITHDRAWN')),
    notes              TEXT,
    version            BIGINT         NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX ix_quotes_group ON supplier_quotes (group_id);
CREATE INDEX ix_quotes_supplier ON supplier_quotes (supplier_id);
ALTER TABLE buying_groups ADD CONSTRAINT fk_group_quote FOREIGN KEY (accepted_quote_id) REFERENCES supplier_quotes (id);

-- A tier starts at min_quantity and runs until the next tier's min_quantity - 1.
CREATE TABLE price_tiers (
    id           UUID PRIMARY KEY,
    group_id     UUID REFERENCES buying_groups (id) ON DELETE CASCADE,
    quote_id     UUID REFERENCES supplier_quotes (id) ON DELETE CASCADE,
    min_quantity INT            NOT NULL CHECK (min_quantity >= 1),
    unit_price   NUMERIC(19, 4) NOT NULL CHECK (unit_price > 0),
    source       VARCHAR(16)    NOT NULL CHECK (source IN ('ESTIMATED', 'SUPPLIER_QUOTED')),
    version      BIGINT         NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT ck_tier_owner CHECK (num_nonnulls(group_id, quote_id) = 1)
);
CREATE UNIQUE INDEX uq_tier_group_min ON price_tiers (group_id, min_quantity) WHERE group_id IS NOT NULL;
CREATE UNIQUE INDEX uq_tier_quote_min ON price_tiers (quote_id, min_quantity) WHERE quote_id IS NOT NULL;

CREATE TABLE group_participants (
    id        UUID PRIMARY KEY,
    group_id  UUID        NOT NULL REFERENCES buying_groups (id) ON DELETE CASCADE,
    user_id   UUID        NOT NULL REFERENCES users (id),
    status    VARCHAR(8)  NOT NULL DEFAULT 'JOINED' CHECK (status IN ('JOINED', 'LEFT')),
    joined_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    left_at   TIMESTAMPTZ,
    version   BIGINT      NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_participant UNIQUE (group_id, user_id)
);
CREATE INDEX ix_participants_user ON group_participants (user_id);

CREATE TABLE commitments (
    id                   UUID PRIMARY KEY,
    group_id             UUID           NOT NULL REFERENCES buying_groups (id),
    user_id              UUID           NOT NULL REFERENCES users (id),
    quantity             INT            NOT NULL CHECK (quantity > 0),
    unit_label           VARCHAR(32)    NOT NULL DEFAULT 'unit',
    currency             VARCHAR(3)        NOT NULL,
    delivery_address     JSONB,
    estimated_unit_price NUMERIC(19, 4),
    estimated_total      NUMERIC(19, 4),
    final_unit_price     NUMERIC(19, 4),
    final_goods_total    NUMERIC(19, 4),
    shared_cost_share    NUMERIC(19, 4),
    platform_fee         NUMERIC(19, 4),
    final_total          NUMERIC(19, 4),
    status               VARCHAR(16)    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CANCELLED', 'LOCKED', 'PAYMENT_PENDING', 'PAID', 'REFUNDED', 'FULFILLED')),
    cancelled_at         TIMESTAMPTZ,
    version              BIGINT         NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ    NOT NULL DEFAULT now()
);
-- At most one live commitment per user per group (cancelled/refunded ones are history).
CREATE UNIQUE INDEX uq_commitment_live ON commitments (group_id, user_id) WHERE status IN ('ACTIVE', 'LOCKED', 'PAYMENT_PENDING', 'PAID', 'FULFILLED');
CREATE INDEX ix_commitments_group_status ON commitments (group_id, status);
CREATE INDEX ix_commitments_user ON commitments (user_id, created_at DESC);

CREATE TABLE commitment_events (
    id            UUID PRIMARY KEY,
    commitment_id UUID        NOT NULL REFERENCES commitments (id) ON DELETE CASCADE,
    event_type    VARCHAR(24) NOT NULL,
    old_quantity  INT,
    new_quantity  INT,
    detail        VARCHAR(200),
    actor_id      UUID,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_commitment_events ON commitment_events (commitment_id, created_at);
