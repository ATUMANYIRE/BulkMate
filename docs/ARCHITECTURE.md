# BulkMate — Architecture

BulkMate is a **universal group-buying platform**. A participant pastes a product URL from any store, an organizer turns it into a group with tiered
prices, participants *commit* (no money moves), and only after the group locks are they asked to *pay*. The platform then buys in bulk from a supplier and
distributes the goods. Nothing in the domain is specific to one retailer.

## Style: modular monolith

One Spring Boot 3.5 / Java 21 application, one PostgreSQL schema, one deployable. Modules are packages under `com.bulkmate`; each owns its entities,
repositories, services and controllers.

| Module | Responsibility |
|---|---|
| `common` | config, `ApiException`/error model, `Money`, idempotency, audit, rate limiting, mail abstraction, settings, domain events |
| `identity` | registration, login, JWT access tokens, rotating refresh tokens, password reset, e-mail verification, roles, TOTP MFA, security events, start-up guards, security config |
| `users` | profile, addresses, notification preferences |
| `ecommerce` | safe URL fetching (SSRF guard, robots), universal extractor, provider adapters (Shopify, WooCommerce, Magento, BigCommerce, Generic) |
| `catalog` | products, variants, identifiers, store listings, categories, search, ingestion |
| `productmatching` | exact/probable/different-variant matching, suggestions with human confirmation |
| `groups` | group entity, lifecycle state machine, deadline scheduler, group queries |
| `commitments` | join / change / withdraw, per-user limits, estimates |
| `pricing` | price tiers, supplier quotes, final-cost calculation (shared cost split, platform fee, savings) |
| `payments` | provider abstraction (collection / refund / status / disbursement interfaces), simulated provider, intent state machine, attempts, webhooks, async refunds, MSISDN handling |
| `outbox` | transactional outbox: durable events, SKIP LOCKED workers, retry/backoff, dead letters, admin replay, metrics and health (`OUTBOX.md`, `WORKERS.md`) |
| `ledger` | immutable double-entry ledger, purchase recognition, settlements, reconciliation and discrepancies (`FINANCIAL_LEDGER.md`) |
| `market` | Rwanda-first market settings: MSISDN normalizer, delivery-zone reference data (`RWANDA_PAYMENTS.md`) |
| `suppliers` | supplier accounts, listings, quotes, purchase orders, supplier providers (manual / simulated) |
| `orders` | orders, distribution (allocation), shipments, fulfillment exceptions, disputes |
| `notifications` | in-app, e-mail and WebSocket delivery driven by domain events |
| `reviews` | buyer reviews of suppliers |
| `administration` | admin APIs, fraud flags, audit view, settings |
| `analytics` | read-only aggregates |
| `dev` | local-only demo seed and e-mail outbox (profile `dev`) |

```mermaid
flowchart LR
  Client[Web / mobile client] -->|REST /api/v1 + STOMP /ws| API
  subgraph API[BulkMate monolith]
    identity --> users
    ecommerce --> catalog --> productmatching
    groups --> commitments
    groups --> pricing
    groups --> payments
    groups --> suppliers
    groups --> orders
    payments -. InternalEvents .-> groups
    suppliers -. InternalEvents .-> groups
    orders -. InternalEvents .-> groups
    groups -. DomainEvents (after commit) .-> notifications
  end
  API --> PG[(PostgreSQL 16 + Flyway)]
  API --> RD[(Redis 7: rate limiting)]
  ecommerce -->|HTTPS, SSRF-guarded| Stores[(Public store pages)]
  payments -- "outbox event (same transaction)" --> PG
  suppliers -- "outbox event (same transaction)" --> PG
  PG -- "claimed with SKIP LOCKED" --> W[Outbox workers]
  W -->|PaymentProvider SPI, no open transaction| PSP[(Simulated now; MTN MoMo / Airtel Money = future)]
  W -->|SupplierProvider SPI| SUP[(Manual / simulated; real API = future)]
  W --> Mail[(SMTP / notifications)]
```

## Design rules that matter

1. **Aggregates reference each other by id**, never by JPA association. Every entity extends `BaseEntity` (application-assigned UUID, optimistic `@Version`,
   timestamps). Schema is owned by **Flyway**; Hibernate runs in `validate` mode.
2. **The group row is the lock.** Every operation that changes a group or its commitments/intents/purchase orders first takes `SELECT … FOR UPDATE` on
   the group, then on child rows. One global lock order means no deadlocks and exact serialisation per group (joins, webhooks, supplier confirmations and
   the scheduler all queue behind each other). `GroupLifecycleService` is the **only writer of group status**; `GroupStatus.canMoveTo` is the transition table.
3. **Modules that would form a cycle talk through in-transaction events.** `payments`, `suppliers` and `orders` never call the group service; they publish
   `InternalEvents` (`PaymentSettled`, `PurchaseRecorded`, `PurchaseFailed`, `OrderSettled`) that `GroupLifecycleService` handles synchronously inside the
   same transaction (and therefore under the same group lock).
4. **Side effects leave through the outbox.** Anything that talks to the outside world (payment provider, refund, supplier, SMTP, notification delivery) is first
   written to `outbox_events` in the **same transaction** as the business change, then performed by a worker with no transaction open. At-least-once delivery,
   idempotent handlers, retry with backoff and jitter, dead letters with admin replay. Lightweight in-process `DomainEvents` still exist for same-JVM listeners and
   WebSocket pushes (after commit; they can fail without undoing anything and dedupe on `(user, key)`).
   One deliberate exception: authentication e-mails (verification, password reset) are sent directly, because the user is waiting for them and the token is
   useless if the request failed; a send failure is logged and the user can request another.
5. **Idempotency.** Joins/updates accept `Idempotency-Key`. The marker row is inserted in the same transaction as the change; duplicates replay the
   stored response, a changed body yields `422 IDEMPOTENCY_KEY_REUSED`. Webhooks dedupe on `(provider, event_id)`; refunds on `(intent, reason key)`.
6. **Money is `BigDecimal` only**, rounded at the currency's minor unit (`Money`; RWF has none); shared costs are split by the largest-remainder method so parts
   always sum exactly to the total. Every captured or refunded amount is also posted to an **immutable, balanced double-entry ledger** in the same transaction; a
   five-minute reconciliation compares payments, refunds, the ledger and supplier purchases and opens discrepancies for a human.
7. **Time comes from one injected `Clock`**; tests move it to exercise deadlines and token expiry.
8. **Honest labelling.** Prices from a store are `ADVERTISED_UNVERIFIED`; tier prices are `ESTIMATED` or `SUPPLIER_QUOTED`; savings are reported as
   estimated / quoted / verified; simulated payments carry `simulated: true` everywhere.

## Security architecture (summary — see SECURITY.md)

Stateless bearer-token API (admin accounts additionally need TOTP MFA when `require-admin-mfa` is on; production start-up refuses unsafe configuration) (Spring OAuth2 resource server, HS256). The principal is **re-loaded from the database on every request**, so suspensions
and role changes apply immediately. Refresh tokens are opaque, hashed and rotated with reuse detection. Roles are never trusted from the token.
Outbound fetches go through a single hardened client (`ecommerce.fetch`).

## Runtime topology

`docker compose` runs three containers: `postgres`, `redis`, `app`. The app needs Redis only for rate limiting (it falls back to in-memory counters if
Redis is unreachable) and PostgreSQL for everything else. Scheduled jobs (deadline sweep, payment-deadline sweep, payment verification, ledger reconciliation, outbox
retention) and the outbox workers run inside the app and are safe to run on several instances at once: each step re-checks state under the group lock, and workers claim
rows with `FOR UPDATE SKIP LOCKED` plus a lease and a fencing token. Shutdown is graceful (the workers stop claiming and finish the batch in flight); a crashed worker's
events are re-claimed when the lease expires. See `OPERATIONS.md`.
