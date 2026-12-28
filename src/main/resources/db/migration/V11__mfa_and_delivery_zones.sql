-- V11: TOTP multi-factor authentication for privileged accounts, and configurable delivery zones.
-- Forward-only; existing rows and behaviour are unchanged (MFA is opt-in per account until bulkmate.security.require-admin-mfa is switched on).

CREATE TABLE user_mfa (
    user_id         UUID PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    secret_enc      TEXT         NOT NULL,                  -- AES-256-GCM, bound to the user id; never returned after enrolment
    confirmed_at    TIMESTAMPTZ,                            -- NULL while enrolment is unconfirmed (it does not protect the account yet)
    last_step       BIGINT       NOT NULL DEFAULT 0,        -- last accepted 30 s time step: a code can be used once
    failed_attempts INT          NOT NULL DEFAULT 0,
    locked_until    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Whether the session that holds a refresh token passed a second factor, so a refreshed access token keeps (or does not gain) that property.
ALTER TABLE refresh_tokens ADD COLUMN mfa_verified BOOLEAN NOT NULL DEFAULT false;

-- Delivery zones: reference data per country. A zone's fee is an indicative local delivery charge kept apart from product prices; it is
-- entered by an administrator, never assumed.
CREATE TABLE delivery_zones (
    id           UUID PRIMARY KEY,
    country_code VARCHAR(2)     NOT NULL,
    code         VARCHAR(40)    NOT NULL,
    name         VARCHAR(100)   NOT NULL,
    currency     VARCHAR(3)     NOT NULL REFERENCES currencies (code),
    fee          NUMERIC(19, 4) NOT NULL DEFAULT 0 CHECK (fee >= 0),
    active       BOOLEAN        NOT NULL DEFAULT true,
    version      BIGINT         NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_delivery_zone UNIQUE (country_code, code)
);
