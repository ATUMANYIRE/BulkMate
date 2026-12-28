# Database

PostgreSQL 16. The schema is created and evolved **only** by Flyway migrations in `src/main/resources/db/migration` (Hibernate `ddl-auto=validate`).
Tested against a real PostgreSQL 16 container (Testcontainers), including the trigger and partial unique indexes below.

| Migration | Contents |
|---|---|
| `V1__identity.sql` | `roles`, `users`, `user_roles`, `refresh_tokens`, `user_tokens`, `addresses`, `user_preferences` |
| `V2__catalog.sql` | `categories`, `ecommerce_providers`, `products`, `product_variants`, `product_identifiers`, `product_listings`, `product_match_candidates` |
| `V3__groups_pricing_suppliers.sql` | `suppliers`, `supplier_listings`, `buying_groups`, `supplier_quotes`, `price_tiers`, `group_participants`, `commitments`, `commitment_events` |
| `V4__payments.sql` | `payment_intents`, `payment_transactions`, `refunds`, `payment_webhook_events`, `simulated_ledger` |
| `V5__orders_fulfillment.sql` | `purchase_orders`, `orders`, `order_allocations` (+ trigger), `shipments`, `fulfillment_exceptions`, `disputes`, `fraud_flags`, `reviews` |
| `V6__platform_seed.sql` | `notifications`, `audit_logs`, `idempotency_records`, `platform_settings`, seed rows (settings, e-commerce providers, categories) |
| `V7__outbox.sql` | `outbox_events` (transactional outbox: lease, attempts, dedupe key, partial indexes) |
| `V8__payment_state_machine.sql` | `payment_status_history`, `payment_attempts`; intent columns `attempt`, `payer_msisdn`, `payer_network`; wider status CHECK, `REQUIRES_PAYMENT` rows renamed `PENDING`; refund cap trigger; `refunds.completed_at`; `notifications.email_sent_at` |
| `V9__ledger.sql` | `currencies`, `ledger_accounts`, `ledger_journals`, `ledger_entries` (balanced + immutable triggers), `settlements`, `reconciliation_discrepancies` |
| `V10__ledger_backfill_and_group_recovery.sql` | backfills receipt/refund journals for pre-ledger payments; `buying_groups.payment_extensions`, `recovery_state`, `recovery_deadline`; `group_repricing_proposals` |
| `V11__mfa_and_delivery_zones.sql` | `user_mfa` (encrypted TOTP secret, hashed recovery codes), `refresh_tokens.mfa_verified`, `delivery_zones` (reference data) |
| `V12__group_list_index.sql` | `ix_groups_created` on `buying_groups (created_at DESC)` (evidence in `PERFORMANCE.md`) |

Rules for changing the schema: add a **new** `V<n>` file; never edit one that has been applied anywhere (Flyway would refuse to start on a checksum mismatch). Pre-BHM-1 databases
(at V6) upgrade straight to V12 on start-up; `UpgradeFromV6IT` seeds legacy data at V6, migrates, and checks the result (see `OPERATIONS.md` for upgrade and rollback limits).

## Entity relationships (by id; no JPA associations)

```mermaid
erDiagram
  users ||--o{ user_roles : has
  users ||--o{ addresses : owns
  products ||--o{ product_variants : has
  product_variants ||--o{ product_listings : "offered as"
  product_variants ||--o{ product_identifiers : identified_by
  product_variants ||--o{ buying_groups : "is bought in"
  users ||--o{ buying_groups : organizes
  buying_groups ||--o{ price_tiers : "estimated tiers"
  suppliers ||--o{ supplier_quotes : submits
  supplier_quotes ||--o{ price_tiers : "quoted tiers"
  buying_groups ||--o{ commitments : receives
  users ||--o{ commitments : makes
  commitments ||--|| payment_intents : "one per commitment"
  payment_intents ||--o{ payment_transactions : records
  payment_transactions ||--o{ refunds : refunded_by
  buying_groups ||--o| purchase_orders : "one live PO"
  purchase_orders ||--o{ order_allocations : allocates
  commitments ||--|| orders : becomes
  orders ||--o{ order_allocations : receives
  orders ||--o{ shipments : ships
  orders ||--o{ fulfillment_exceptions : may_have
  orders ||--o{ disputes : may_have
  orders ||--o| reviews : rated_by
  suppliers ||--o{ reviews : receives
```

## Conventions
* Primary keys are application-generated UUIDs. Every mutable table has `version` (optimistic lock), `created_at`, `updated_at`. Append-only tables
  (`commitment_events`, `audit_logs`, `idempotency_records`, `payment_webhook_events`, `simulated_ledger`) omit what they do not need.
* Money columns are `NUMERIC(19,4)`; currency codes are `VARCHAR(3)` (ISO-4217, validated in code and, for the ledger, against `currencies.minor_units`: RWF has 0 minor units). No floating point anywhere.
* The ledger tables, `outbox_events`, `payment_status_history` and `delivery_zones` follow the same UUID/timestamp conventions; the ledger tables are insert-only.
* Status columns are `VARCHAR` with `CHECK` constraints listing the legal values (the group CHECK contains all twelve lifecycle states).

## Constraints that enforce business rules
| Constraint | Rule |
|---|---|
| `uq_commitment_live` (partial unique on `commitments(group_id, user_id)` for live statuses) | one live commitment per user per group; cancelled/refunded ones are history |
| `payment_intents.commitment_id UNIQUE`, `provider_reference UNIQUE`, `idempotency_key UNIQUE` | one intent per commitment; no duplicate provider objects |
| `uq_txn_provider (provider_code, provider_transaction_id)` | a provider transaction is recorded once |
| `payment_transactions.status IN ('SUCCEEDED','FAILED','REJECTED')` | `REJECTED` = captured by the provider but not accepted (mismatch/duplicate/late) and refunded |
| `uq_webhook_event (provider_code, event_id)` | webhook de-duplication |
| `refunds.idempotency_key UNIQUE` | one refund per `(intent, reason key)` |
| `uq_po_group_live` (partial unique on `purchase_orders(group_id)`) | a group has at most one live purchase order |
| `orders.commitment_id UNIQUE`, `ck allocated_quantity <= quantity` | one order per commitment; never over-allocate an order |
| **trigger `trg_allocation_cap`** → `enforce_allocation_cap()` | `SUM(order_allocations.quantity)` for a purchase order can never exceed `purchase_orders.purchased_quantity` (locks the PO row, raises `23514`) |
| `uq_tier_group_min`, `uq_tier_quote_min`, `ck_tier_owner` | tiers belong to exactly one of group/quote and have unique start quantities |
| `ck_group_deadline`, `ck_group_max_qty`, `ck_pickup_location` | deadline after start; max ≥ target; pickup groups need a location |
| `uq_notification_dedupe (user_id, dedupe_key)` | a notification is delivered once |
| `uq_outbox_dedupe` (partial unique on `outbox_events(dedupe_key)`), `ck_outbox_lease` | one event per business fact; a `PROCESSING` event always has a lease |
| **trigger `trg_refund_cap`** | live refunds of a payment transaction can never add up to more than it collected (also a service check) |
| `payment_attempts` `uq_attempt (intent_id, attempt)`, unique `merchant_reference` and `provider_reference` | one row per participant-started attempt; callbacks for old attempts stay matchable |
| **triggers on `ledger_entries`** | each currency's minor units are respected; a journal must balance (deferred, checked at commit) and have at least two entries |
| **triggers on `ledger_journals` / `ledger_entries`** | no `UPDATE`, `DELETE` or `TRUNCATE`; corrections are compensating journals (`reverses_journal_id` unique) |
| `ledger_journals.idempotency_key UNIQUE` | re-delivered event cannot post twice |
| `reconciliation_discrepancies.dedupe_key UNIQUE` | the same finding is recorded once while it stands |
| `uq_users_email_lower` | case-insensitive unique e-mail |

## Seed data
`V6` seeds `platform_settings` (`platform.fee.percent=3.00`, `platform.fee.fixed=0.00`, `pricing.require_supplier_quote=false`,
`groups.default_payment_window_hours=48`, `groups.max_duration_days=90`, `payments.reconcile_after_minutes=15`), the five e-commerce providers and eight
top-level categories. Demo users/products/groups are seeded **only** by the `dev` profile (`DevSeeder`), never by migrations.
