# Development status

An honest inventory (updated after the BHM-1 hardening pass). Five categories, used consistently across the docs:

* **Implemented & tested** — runs for real in this codebase and is covered by automated tests that execute against real PostgreSQL and Redis (Testcontainers).
* **Implemented, not externally verified** — implemented and tested against local containers or scripted fakes, but the real-world counterpart (a provider, a restore drill, a scrape pipeline) was not available, so the behaviour against it is unknown.
* **Partially implemented** — works, with a limit stated in the notes.
* **Awaiting credentials** — the code path or SPI exists, but it cannot be exercised without an account/secret that is not in this repository. Not claimed as working.
* **Simulated (dev/test only)** — a stand-in that behaves like the real thing for local development and tests. It is blocked in `prod` by start-up guards and is labelled `simulated` in the data.
* **Not implemented.**

## Matrix

| Area | Status | Notes |
|---|---|---|
| Accounts, JWT access tokens, refresh rotation with reuse detection, logout/logout-all, password reset & change, e-mail verification, lockout after repeated failures | Implemented & tested | `AuthIT` |
| Roles (CUSTOMER, GROUP_ORGANIZER, SUPPLIER, ADMIN, SUPER_ADMIN), object-level authorization, admin role management | Implemented & tested | `AuthIT`, `GroupRulesIT` |
| Product URL extraction: generic (JSON-LD/microdata/OpenGraph/HTML), Shopify, WooCommerce, Magento & BigCommerce *page* data | Implemented & tested | Against local fixture stores; **not** tested against live retailers |
| SSRF defences (scheme/port allow-list, private/loopback/link-local/metadata blocking, DNS pinning against rebinding, redirect re-validation, timeouts, size & content-type limits, robots.txt) | Implemented & tested | `UrlGuardTest`, `SafeHttpFetcherTest`, `ProductExtractionTest` |
| Cross-store product matching (GTIN/MPN/brand/measure/title) with confidence + review queue | Implemented & tested | `ProductCatalogIT`, `ParsersTest` |
| Group lifecycle — all 12 states, legal transitions only, deadline processing, lock policies, withdraw/re-open | Implemented & tested | `GroupStatusTest`, `GroupFlowIT`, `GroupRulesIT` |
| Commitments (join/change/withdraw), per-user and group limits, delivery address snapshot, idempotency, concurrent joins | Implemented & tested | `GroupRulesIT` (incl. racing threads) |
| Tiered pricing, shared-cost split (largest remainder), platform fee, savings, price-to-next-tier | Implemented & tested | `PricingServiceTest`, `MoneyTest` |
| Commit-then-pay: intents per participant, payment deadline, partial-payment failure with refunds | Implemented & tested | `GroupFlowIT` |
| Webhooks: HMAC verification, replay/duplicate de-duplication (also 8 concurrent copies), amount/currency/merchant-reference cross-check, late/duplicate payment refunds, fraud flags | Implemented & tested | `PaymentWebhookIT`, `GroupConcurrencyIT`; load run: 3 deliveries + 1 forged per payment |
| Payment intent state machine (12 states, one writer, history table), attempts, merchant references, `PENDING` replaces `REQUIRES_PAYMENT` in the API | Implemented & tested | `PaymentIntentStatusTest`, `MobileMoneyFlowIT`, `UpgradeFromV6IT` |
| Transactional outbox: durable events, SKIP LOCKED claim, lease + fencing, retry/backoff/jitter, dead letters + replay, metrics, health | Implemented & tested | `OutboxIT`, `OutboxWorkerIT`, `DatabaseOutageIT`; throughput measured (`LOAD_TESTING.md`) |
| Provider calls and e-mail/notification delivery moved out of database transactions | Implemented & tested | `FailureInjectionIT`, `PaymentWebhookIT`. Authentication e-mails (verify, reset) are still sent directly |
| Asynchronous refunds (idempotent, capped by a DB trigger, retried, admin retry of `FAILED`) and reconciliation of lost webhooks | Implemented & tested | `PaymentWebhookIT`, `FailureInjectionIT`, `GroupConcurrencyIT` |
| Double-entry ledger (immutable, balanced, per-currency minor units), purchase recognition, settlements recorded by an admin, reconciliation with discrepancies | Implemented & tested | `LedgerIT`, `UpgradeFromV6IT` (backfill) |
| Group payment recovery: `ALL_OR_REFUND`, `WAIT_AND_RETRY`, grace period | Implemented & tested | `WaitAndRetryRecoveryIT`, `GroupFlowIT` |
| `SHRINK_IF_REPRICED` | **Partially implemented** | only when nobody would pay more; **no top-up payments** (falls back to `ALL_OR_REFUND`) |
| TOTP MFA for administrators (encrypted secret, replay-proof, lockout, admin reset), admin session TTL, security events, login-spray signal, production start-up guards | Implemented & tested | `MfaIT`, `SecurityHardeningIT`, `StartupGuardsTest`. The spray detector is in memory, **per instance** (partial) |
| Rwanda-first groundwork: MSISDN normalizer, delivery-zone reference data, mobile-money-shaped provider interfaces, provider configuration + production guard | Implemented & tested | `MsisdnNormalizerTest`, `DeliveryZoneIT`, `StartupGuardsTest`. Delivery zones are **not** wired into pricing (partial) |
| N+1 elimination on list endpoints; `ix_groups_created` | Implemented & tested | `QueryCountIT` (statement counts do not grow with rows), `PERFORMANCE.md` |
| Failure behaviour: provider faults, DLQ + replay, supplier unreachable, PostgreSQL connection loss, Redis outage, process kill under load | Implemented & tested | `FailureInjectionIT`, `DatabaseOutageIT`, `RedisRateLimiterOutageTest`; kill/PG-restart under load in `LOAD_TESTING.md` (local containers only) |
| Upgrade of a V6 database to V12 with legacy data | Implemented & tested | `UpgradeFromV6IT` |
| Load tests (k6) at 10/25/50/100 VUs with invariant checks | Implemented & run once | one laptop VM; `LOAD_TESTING.md` |
| Backup / restore commands, outbox and DLQ runbooks | **Implemented but not externally verified** | `OPERATIONS.md`; the restore procedure was **not drilled** |
| Prometheus metrics | **Partially implemented** | exposed, but need an admin token; no management port, no dashboards or alert rules in the repo |
| Container image / dependency scan | One-off scan, see `SECURITY_REVIEW_BHM1.md` | not part of the build |
| Supplier onboarding/approval, listings, tiered quotes, quote acceptance, manual purchase orders | Implemented & tested | `GroupFlowIT`, `GroupRulesIT` |
| Purchase outcomes: success, failure (everyone refunded), short supply (proportional allocation, partial refunds, exception record) | Implemented & tested | `GroupFlowIT` |
| Allocation can never exceed purchased quantity (service check **and** DB trigger) | Implemented & tested | `GroupFlowIT` (bypasses the service on purpose) |
| Orders, shipments, pickup, delivery, receipt confirmation, fulfilment exceptions, disputes, reviews | Implemented & tested | `FulfillmentIT` |
| Notifications: in-app feed, WebSocket push (authenticated STOMP), e-mail via outbox/SMTP | Implemented & tested | `FulfillmentIT`, `WebSocketSecurityIT`; real SMTP delivery not exercised |
| Admin APIs, analytics aggregates, audit log, platform settings | Implemented & tested | `FulfillmentIT`, `GroupRulesIT` |
| Rate limiting (Redis), request-size cap, error hygiene, security headers, CORS, token tampering | Implemented & tested | `RateLimitIT`, `SecurityHardeningIT` |
| Flyway migrations, Hibernate `validate`, Docker image, Compose stack | Implemented & verified | Stack started and smoke-tested — see "Verification" below |
| **Payments with a real PSP or Mobile Money** (MTN MoMo, Airtel Money, Stripe, Flutterwave…) | **Not implemented; awaiting credentials and the providers' documentation** | The SPI is complete (collection, status, refund, disbursement interfaces, payer details, attempts) but **no real adapter exists**: the official MTN/Airtel documentation was not reachable, and guessing a payment API was not acceptable. **No real Mobile Money flow was tested.** Prod refuses to lock groups until an adapter is registered |
| Simulated payment provider | Simulated (dev/test) | HMAC-signed fake webhooks and a ledger table. **No money moves.** Disabled and rejected in `prod` |
| **Real supplier purchasing** (placing orders through supplier/retailer APIs) | **Not implemented** | `integration_mode=API` is rejected with 501. Purchasing is `MANUAL` (supplier/admin confirms) or `SIMULATED` (scripted, dev/test) |
| Magento REST / BigCommerce Catalog API clients | Awaiting credentials | `CredentialedProvider` hook exists; no client written |
| Retailer checkout automation / "buy it for me" | Not implemented, and deliberately not planned | Would require bypassing access controls |
| SMTP e-mail delivery | Awaiting credentials | Set `MAIL_HOST…`; without it e-mails go to the in-memory outbox |
| Payouts / disbursement to suppliers, automatic import of provider statements, top-up payments, currency conversion, tax/VAT, invoicing | Not implemented | Groups are single-currency; supplier payment happens outside the platform; settlements are typed in by a SUPER_ADMIN |
| WebAuthn, OAuth/social login, KYC, MFA for ordinary users as a requirement | Not implemented | TOTP is available to everyone, required only for administrators |
| Separate management port, WAL archiving / point-in-time recovery configuration, PII encryption at rest | Not implemented | see `OPERATIONS.md`, `SECURITY_REVIEW_BHM1.md` |
| Web frontend (`frontend/`) | **Partially implemented** | buyer journey, store-link products, booking, sharing, notifications, organiser basics, read-only admin; added after BHM-1, see `FRONTEND.md`. Since then one backend change: earlier bookers are now notified of new bookings (suite: 248 tests) |

## Verification
Measured on 2026-12-24 (Java 21, Gradle 8.14.3, Spring Boot 3.5.16 with the patch overrides listed in `build.gradle`, Testcontainers with PostgreSQL 16 and Redis 7, a Colima VM with 4 vCPUs / 6 GiB on an Intel i9 laptop):

* **`./gradlew cleanTest test` - 247 tests in 39 classes, 0 failed, 0 skipped** (3 min 14 s; the BHM-1 baseline was 169 tests). The count comes from the JUnit XML reports, not from a log.

  | Area | Classes (tests) |
  |---|---|
  | URL safety / extraction / catalogue | `UrlGuardTest` 44, `SafeHttpFetcherTest` 14, `ProductExtractionTest` 15, `ParsersTest` 15, `ProductCatalogIT` 12 |
  | Money / pricing / distribution | `MoneyTest` 5, `PricingServiceTest` 7, `DistributionSplitTest` 5 |
  | Groups, commitments | `GroupFlowIT` 8, `GroupRulesIT` 10, `GroupStatusTest` 5, **`GroupConcurrencyIT` 6** |
  | Payments | `PaymentWebhookIT` 7, `PaymentIntentStatusTest` 3, `MobileMoneyFlowIT` 3, `RecoveryPoliciesIT` 3, `ShrinkRecoveryIT` 5, `WaitAndRetryRecoveryIT` 2 |
  | Outbox / failure injection | `OutboxIT` 11, `OutboxWorkerIT` 4, `FailureInjectionIT` 4, `DatabaseOutageIT` 1, `RedisRateLimiterOutageTest` 1 |
  | Ledger / migration / performance | `LedgerIT` 8, `UpgradeFromV6IT` 4, `QueryCountIT` 2 |
  | Identity / security | `AuthIT` 11, `SecurityHardeningIT` 7, `MfaIT` 5, `AdminMfaEnforcementIT` 1, `TotpTest` 3, `StartupGuardsTest` 4, `LoginAnomalyDetectorTest` 2, `RateLimitIT` 1, `RedactingConverterTest` 2, `WebSocketSecurityIT` 2 |
  | Market / orders | `MsisdnNormalizerTest` 3, `DeliveryZoneIT` 1, `FulfillmentIT` 1 |

* **Packaging**: `./gradlew bootJar` produces `build/libs/bulkmate.jar` (83,006,578 bytes). **Docker smoke (2026-12-24, from an empty database and a fresh image build with the final code):** `docker compose up -d --build` (project `bulkmate-load`, overlay for load tests) started PostgreSQL, Redis and the app, all three *healthy*; Flyway applied **V1-V12** (12 rows, 52 public tables); readiness `UP`; k6 smoke runs (browse, search, join, commitments, admin at 25 VUs, target+webhooks at 50 VUs) had no 5xx and all 14 invariants 0. **Production profile** (`SPRING_PROFILES_ACTIVE=prod`) was run as a separate container against a second empty database: (a) with MFA enforcement left at its default it **refused to start** (`StartupGuards`), (b) with simulated payments forced on it **refused to start**, (c) with a safe configuration it started, applied V1-V12, logged one JSON object per line (55 lines checked), did **not** log a probe e-mail address or password after a failed login, answered 401 for `/actuator/prometheus`, `/actuator/metrics` and `/api/v1/admin/**` without a token, 404 for Swagger/OpenAPI (disabled in prod), and returned the CSP/nosniff/frame/referrer headers. No HSTS was seen because the probe used plain HTTP (set it at the TLS proxy). The stack, containers, volumes and images were removed afterwards.
* **Load and failure runs** (k6, 28 runs at 10/25/50/100 virtual users, kill -9 and PostgreSQL restart under load): `LOAD_TESTING.md`. No 5xx, all 14 invariants 0 after every run.
* **What this does not prove**: the whole flow was exercised against *simulated* payments and suppliers; nothing ran against a real PSP, Mobile Money provider, supplier, retailer or SMTP server; load results are from one laptop VM shared with the load generator; no soak test; no external security review or penetration test; the backup restore was not drilled.
* **Defects that testing found and that are fixed** (so the matrix above is not just a claim):
  * *Found by the BHM-1 load and failure runs:* the scheduled ledger reconciliation never ran in a deployed app (a `NullPointerException` in the scheduler, only ever exercised through the admin endpoint); the outbox worker could deliver only 4 events per second; dev log lines were not broken (`%n` literal); two admin-trigger audit gaps and a missing CSP header (review); an invalid `application.yml` Hikari duration format (`"5s"` where milliseconds are required) that stopped the application context from starting; 42 known CVEs in the dependency set (13 remain, see `SECURITY_REVIEW_BHM1.md`).
  * *Found earlier:* a Hibernate flush-order bug that let the allocation cap trigger fire before `purchased_quantity` was written; a rejected duplicate/late/mismatched payment could flip the *original* payment's intent to `REFUNDED` (now a `REJECTED` transaction status); reconciliation looked at only the first 200 stale intents (now keyset paging); two concurrent first-time creations of a user's notification preferences could collide on the unique key (now `INSERT ... ON CONFLICT DO NOTHING`).
* **Honest caveat about `V11`**: after writing `V11__mfa_and_delivery_zones.sql` I changed `delivery_zones.country_code` from `CHAR(2)` to `VARCHAR(2)` because Hibernate's schema validation rejected `bpchar`. `V11` had only ever been applied to throw-away test databases, never to a real one, so no checksum conflict can exist anywhere; had it shipped, this would have needed a `V13`.
* **Test-run caveat**: on this laptop, macOS "Maintenance Sleep" cycles and stalls can make a long-running test fail on a timing assumption (a 15-minute access token expired mid-test once). Rerun an isolated failure after a long pause before debugging. The Testcontainers environment variables for Colima are in `README.md`.

## Known limitations
* **No real payment provider** (see the matrix). Everything payment-related was exercised against the simulated provider and a test-only mobile-money-shaped subclass, never against MTN, Airtel or any real endpoint, so the real providers' timing, error codes, callback formats and reconciliation behaviour are unknown.
* **A missed payment deadline fails the whole group by default.** `WAIT_AND_RETRY` and `SHRINK_IF_REPRICED` exist, but the latter cannot ask anyone to pay more (no top-ups), which is the usual outcome of a shrunk group.
* **No payouts or settlement automation**: the ledger records what suppliers are owed and what was collected; moving money to suppliers is manual, settlements are entered by hand, provider statements are not imported.
* **Single currency per group**, no conversion. Supported currencies are an allow-list (`bulkmate.pricing.supported-currencies`); ledger minor units come from the `currencies` table.
* **HS256 with a single signing key**: rotating `JWT_SECRET` logs everyone out. No key-ID based rotation.
* **Rate limiting** is a fixed window per minute in Redis. If Redis is down it degrades to a per-instance in-memory window (still limits, but not across instances).
* **Reconciliation scans whole tables** every 5 minutes (about 1.1 s of database time at 196 k payments); fine for now, to be windowed above millions of rows (`PERFORMANCE.md`).
* **Login-anomaly detection is in memory, per instance.**
* **Metrics need an admin token**; there is no management port or scrape credential, and no dashboards or alert rules in the repository.
* **Backups are documented, not drilled**: the restore procedure in `OPERATIONS.md` was not run. No WAL archiving / PITR setup.
* **Migrations are forward-only**; rollback means restoring a backup. A V6 database upgrades straight to V12 and is not a rolling upgrade.
* **Several application instances** are covered by tests that run workers and sweeps concurrently, not by a multi-container deployment.
* **Authentication e-mails** (verification, password reset) are sent directly, not through the outbox.
* **`notifications.in_app=false`** suppresses the WebSocket push only; the notification is still stored in the feed so nothing is lost.
* `createdAt/updatedAt` are stamped by Hibernate using the system clock, while business deadlines use the injectable `Clock`; they only differ in tests that move the clock.
* Product extraction is best-effort: pages that render prices only with JavaScript, or sit behind bot protection, are not extracted (and no attempt is made to bypass that).
* No external security audit or penetration test, no production-readiness claim (see `SECURITY_REVIEW_BHM1.md`).

## Remaining work (in priority order)
1. A real Mobile Money adapter (MTN MoMo, Airtel Money) written against the providers' own documentation and sandbox, with contract tests (`RWANDA_PAYMENTS.md` lists what must be verified first).
2. Supplier payout/disbursement and provider-statement import, so settlements stop being typed in.
3. A management port or scrape credential for Prometheus, plus dashboards and alert rules; a restore drill and WAL archiving.
4. Top-up payments (a second intent per commitment), which would make `SHRINK_IF_REPRICED` useful.
5. Supplier API adapters (per supplier) behind `SupplierProvider`; authenticated Magento / BigCommerce clients.
6. Wire delivery zones into pricing; windowed reconciliation; shared (Redis) login-anomaly state; JWKS key rotation.
