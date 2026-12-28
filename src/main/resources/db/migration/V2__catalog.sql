-- Catalog, e-commerce providers, product matching ---------------------------------
CREATE TABLE categories (
    id         UUID PRIMARY KEY,
    name       VARCHAR(120) NOT NULL,
    slug       VARCHAR(140) NOT NULL UNIQUE,
    parent_id  UUID REFERENCES categories (id),
    version    BIGINT      NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE ecommerce_providers (
    code                 VARCHAR(32) PRIMARY KEY,
    display_name         VARCHAR(100) NOT NULL,
    integration_mode     VARCHAR(24)  NOT NULL CHECK (integration_mode IN ('PUBLIC_PAGE', 'PUBLIC_API', 'AUTHENTICATED_API')),
    requires_credentials BOOLEAN      NOT NULL DEFAULT FALSE,
    enabled              BOOLEAN      NOT NULL DEFAULT TRUE,
    notes                TEXT
);

CREATE TABLE products (
    id                  UUID PRIMARY KEY,
    name                VARCHAR(500) NOT NULL,
    family_key          VARCHAR(500) NOT NULL,
    brand               VARCHAR(200),
    brand_key           VARCHAR(200),
    description         TEXT,
    category_id         UUID REFERENCES categories (id),
    images              JSONB        NOT NULL DEFAULT '[]'::jsonb,
    specifications      JSONB        NOT NULL DEFAULT '{}'::jsonb,
    verification_status VARCHAR(24)  NOT NULL DEFAULT 'UNVERIFIED' CHECK (verification_status IN ('UNVERIFIED', 'SUPPLIER_VERIFIED', 'ADMIN_VERIFIED', 'REJECTED')),
    created_by          UUID,
    version             BIGINT       NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_products_brand_family ON products (brand_key, family_key);
CREATE INDEX ix_products_category ON products (category_id);
CREATE INDEX ix_products_name_lower ON products (lower(name));

CREATE TABLE product_variants (
    id                   UUID PRIMARY KEY,
    product_id           UUID         NOT NULL REFERENCES products (id) ON DELETE CASCADE,
    canonical_variant_id UUID REFERENCES product_variants (id),
    name                 VARCHAR(500),
    sku                  VARCHAR(120),
    attributes           JSONB        NOT NULL DEFAULT '{}'::jsonb,
    variant_key          VARCHAR(300) NOT NULL,
    measure_value        NUMERIC(18, 4),
    measure_unit         VARCHAR(8),
    package_quantity     INT          NOT NULL DEFAULT 1 CHECK (package_quantity >= 1),
    version              BIGINT       NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_variant_key UNIQUE (product_id, variant_key),
    CONSTRAINT ck_measure_pair CHECK ((measure_value IS NULL) = (measure_unit IS NULL)),
    CONSTRAINT ck_not_own_canonical CHECK (canonical_variant_id IS DISTINCT FROM id)
);
CREATE INDEX ix_variants_product ON product_variants (product_id);

-- GTIN values are stored zero-padded to 14 digits so UPC-A/EAN-13/GTIN-14 compare equal.
-- SKU/MPN are only meaningful inside a scope (store host or brand), GTIN is global (scope = '').
CREATE TABLE product_identifiers (
    id         UUID PRIMARY KEY,
    product_id UUID         NOT NULL REFERENCES products (id) ON DELETE CASCADE,
    variant_id UUID         NOT NULL REFERENCES product_variants (id) ON DELETE CASCADE,
    id_type    VARCHAR(8)   NOT NULL CHECK (id_type IN ('GTIN', 'SKU', 'MPN')),
    value      VARCHAR(64)  NOT NULL,
    format     VARCHAR(12),
    scope      VARCHAR(255) NOT NULL DEFAULT '',
    version    BIGINT       NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_identifier UNIQUE (id_type, value, scope)
);
CREATE INDEX ix_identifiers_variant ON product_identifiers (variant_id);

CREATE TABLE product_listings (
    id                    UUID PRIMARY KEY,
    product_id            UUID          NOT NULL REFERENCES products (id) ON DELETE CASCADE,
    variant_id            UUID          NOT NULL REFERENCES product_variants (id) ON DELETE CASCADE,
    provider_code         VARCHAR(32)   NOT NULL REFERENCES ecommerce_providers (code),
    store_host            VARCHAR(255)  NOT NULL,
    canonical_url         TEXT          NOT NULL,
    source_url            TEXT          NOT NULL,
    title                 VARCHAR(500),
    advertised_price      NUMERIC(19, 4) CHECK (advertised_price IS NULL OR advertised_price >= 0),
    currency              VARCHAR(3),
    availability          VARCHAR(32),
    extraction_source     VARCHAR(24)   NOT NULL,
    extraction_confidence NUMERIC(4, 3) NOT NULL CHECK (extraction_confidence BETWEEN 0 AND 1),
    field_provenance      JSONB         NOT NULL DEFAULT '{}'::jsonb,
    warnings              JSONB         NOT NULL DEFAULT '[]'::jsonb,
    verification_status   VARCHAR(24)   NOT NULL DEFAULT 'UNVERIFIED' CHECK (verification_status IN ('UNVERIFIED', 'SUPPLIER_VERIFIED', 'ADMIN_VERIFIED', 'REJECTED')),
    extracted_at          TIMESTAMPTZ   NOT NULL,
    submitted_by          UUID REFERENCES users (id),
    version               BIGINT        NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_listing UNIQUE (canonical_url, variant_id),
    CONSTRAINT ck_price_has_currency CHECK (advertised_price IS NULL OR currency IS NOT NULL)
);
CREATE INDEX ix_listings_variant ON product_listings (variant_id);
CREATE INDEX ix_listings_product ON product_listings (product_id);
CREATE INDEX ix_listings_source_url ON product_listings (source_url);

CREATE TABLE product_match_candidates (
    id                   UUID PRIMARY KEY,
    source_listing_id    UUID REFERENCES product_listings (id) ON DELETE CASCADE,
    source_variant_id    UUID REFERENCES product_variants (id) ON DELETE CASCADE,
    candidate_variant_id UUID          NOT NULL REFERENCES product_variants (id) ON DELETE CASCADE,
    match_type           VARCHAR(32)   NOT NULL,
    confidence           NUMERIC(4, 3) NOT NULL CHECK (confidence BETWEEN 0 AND 1),
    status               VARCHAR(16)   NOT NULL CHECK (status IN ('AUTO_MATCHED', 'SUGGESTED', 'CONFIRMED', 'REJECTED')),
    explanation          JSONB         NOT NULL DEFAULT '[]'::jsonb,
    resolved_by          UUID REFERENCES users (id),
    resolved_at          TIMESTAMPTZ,
    version              BIGINT        NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT ck_candidate_source CHECK (source_listing_id IS NOT NULL OR source_variant_id IS NOT NULL),
    CONSTRAINT ck_candidate_not_self CHECK (source_variant_id IS DISTINCT FROM candidate_variant_id)
);
CREATE UNIQUE INDEX uq_candidate_pair ON product_match_candidates (source_variant_id, candidate_variant_id) WHERE source_variant_id IS NOT NULL;
CREATE INDEX ix_candidates_source_variant ON product_match_candidates (source_variant_id);
CREATE INDEX ix_candidates_candidate ON product_match_candidates (candidate_variant_id);
