-- Procurement, orders, distribution, fulfillment, disputes, fraud, reviews -----------------
CREATE TABLE purchase_orders (
    id                 UUID PRIMARY KEY,
    group_id           UUID           NOT NULL REFERENCES buying_groups (id),
    supplier_id        UUID           NOT NULL REFERENCES suppliers (id),
    quote_id           UUID REFERENCES supplier_quotes (id),
    status             VARCHAR(12)    NOT NULL CHECK (status IN ('DRAFT', 'SUBMITTED', 'PURCHASED', 'FAILED', 'CANCELLED')),
    currency           VARCHAR(3)        NOT NULL,
    ordered_quantity   INT            NOT NULL CHECK (ordered_quantity > 0),
    purchased_quantity INT CHECK (purchased_quantity >= 0),
    unit_cost          NUMERIC(19, 4) NOT NULL CHECK (unit_cost > 0),
    shared_cost        NUMERIC(19, 4) NOT NULL DEFAULT 0,
    total_cost         NUMERIC(19, 4),
    supplier_reference VARCHAR(128),
    failure_reason     VARCHAR(300),
    notes              TEXT,
    submitted_at       TIMESTAMPTZ,
    purchased_at       TIMESTAMPTZ,
    version            BIGINT         NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_po_group_live ON purchase_orders (group_id) WHERE status IN ('DRAFT', 'SUBMITTED', 'PURCHASED');
CREATE INDEX ix_po_supplier ON purchase_orders (supplier_id, status);

CREATE TABLE orders (
    id                UUID PRIMARY KEY,
    group_id          UUID           NOT NULL REFERENCES buying_groups (id),
    user_id           UUID           NOT NULL REFERENCES users (id),
    commitment_id     UUID           NOT NULL UNIQUE REFERENCES commitments (id),
    purchase_order_id UUID REFERENCES purchase_orders (id),
    status            VARCHAR(20)    NOT NULL CHECK (status IN ('AWAITING_PURCHASE', 'ALLOCATED', 'SHIPPED', 'READY_FOR_PICKUP', 'DELIVERED', 'EXCEPTION', 'CANCELLED', 'REFUNDED')),
    quantity          INT            NOT NULL CHECK (quantity > 0),
    allocated_quantity INT           NOT NULL DEFAULT 0 CHECK (allocated_quantity >= 0 AND allocated_quantity <= quantity),
    amount_paid       NUMERIC(19, 4) NOT NULL,
    currency          VARCHAR(3)        NOT NULL,
    fulfillment_type  VARCHAR(16)    NOT NULL CHECK (fulfillment_type IN ('DELIVERY', 'PICKUP')),
    delivery_address  JSONB,
    pickup_location   TEXT,
    delivered_at      TIMESTAMPTZ,
    version           BIGINT         NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX ix_orders_user ON orders (user_id, created_at DESC);
CREATE INDEX ix_orders_group ON orders (group_id);

CREATE TABLE order_allocations (
    id                UUID PRIMARY KEY,
    order_id          UUID        NOT NULL REFERENCES orders (id),
    purchase_order_id UUID        NOT NULL REFERENCES purchase_orders (id),
    quantity          INT         NOT NULL CHECK (quantity > 0),
    version           BIGINT      NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_allocation UNIQUE (order_id, purchase_order_id)
);

-- Hard database invariant: allocations can never exceed what was actually purchased.
-- The PO row is locked first so concurrent allocators serialize.
CREATE FUNCTION enforce_allocation_cap() RETURNS trigger AS $$
DECLARE
    purchased INT;
    allocated BIGINT;
BEGIN
    SELECT purchased_quantity INTO purchased FROM purchase_orders WHERE id = NEW.purchase_order_id FOR UPDATE;
    SELECT COALESCE(SUM(quantity), 0) INTO allocated FROM order_allocations
        WHERE purchase_order_id = NEW.purchase_order_id AND id <> NEW.id;
    IF purchased IS NULL OR allocated + NEW.quantity > purchased THEN
        RAISE EXCEPTION 'allocation exceeds purchased quantity (purchase_order %, purchased %, allocated %, requested %)',
            NEW.purchase_order_id, purchased, allocated, NEW.quantity USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_allocation_cap BEFORE INSERT OR UPDATE ON order_allocations
    FOR EACH ROW EXECUTE FUNCTION enforce_allocation_cap();

CREATE TABLE shipments (
    id                 UUID PRIMARY KEY,
    order_id           UUID        NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    carrier            VARCHAR(100),
    tracking_number    VARCHAR(120),
    status             VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'IN_TRANSIT', 'READY_FOR_PICKUP', 'DELIVERED', 'FAILED')),
    shipped_at         TIMESTAMPTZ,
    estimated_delivery TIMESTAMPTZ,
    delivered_at       TIMESTAMPTZ,
    notes              TEXT,
    version            BIGINT      NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_shipments_order ON shipments (order_id);

CREATE TABLE fulfillment_exceptions (
    id          UUID PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    group_id    UUID        NOT NULL REFERENCES buying_groups (id),
    type        VARCHAR(24) NOT NULL CHECK (type IN ('SHORT_SUPPLY', 'DAMAGED', 'LOST', 'UNDELIVERABLE', 'OTHER')),
    description TEXT,
    status      VARCHAR(12) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    reported_by UUID,
    resolved_by UUID,
    resolved_at TIMESTAMPTZ,
    version     BIGINT      NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_exceptions_group ON fulfillment_exceptions (group_id, status);

CREATE TABLE disputes (
    id          UUID PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    group_id    UUID        NOT NULL REFERENCES buying_groups (id),
    user_id     UUID        NOT NULL REFERENCES users (id),
    reason      TEXT        NOT NULL,
    status      VARCHAR(24) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'INVESTIGATING', 'RESOLVED_REFUND', 'RESOLVED_REJECTED')),
    resolution  TEXT,
    resolved_by UUID,
    version     BIGINT      NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_disputes_status ON disputes (status);

CREATE TABLE fraud_flags (
    id                UUID PRIMARY KEY,
    user_id           UUID REFERENCES users (id),
    group_id          UUID REFERENCES buying_groups (id),
    payment_intent_id UUID REFERENCES payment_intents (id),
    reason            VARCHAR(300) NOT NULL,
    severity          VARCHAR(8)   NOT NULL CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH')),
    status            VARCHAR(12)  NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLEARED', 'CONFIRMED')),
    created_by        UUID,
    resolved_by       UUID,
    resolved_at       TIMESTAMPTZ,
    version           BIGINT       NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_flag_target CHECK (num_nonnulls(user_id, group_id, payment_intent_id) >= 1)
);

CREATE TABLE reviews (
    id          UUID PRIMARY KEY,
    order_id    UUID        NOT NULL UNIQUE REFERENCES orders (id),
    reviewer_id UUID        NOT NULL REFERENCES users (id),
    supplier_id UUID        NOT NULL REFERENCES suppliers (id),
    rating      INT         NOT NULL CHECK (rating BETWEEN 1 AND 5),
    comment     VARCHAR(2000),
    version     BIGINT      NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_reviews_supplier ON reviews (supplier_id);
