# BulkMate — backend

A universal, e-commerce-agnostic **group-buying platform**: people pool demand for the same product, the group hits a quantity target, everyone pays **after** the group locks, a supplier fulfils one bulk purchase, and the goods are distributed back to the members — with refunds on every failure path.

Java 21 · Spring Boot 3.5 · Gradle · PostgreSQL 16 · Flyway · Spring Security + JWT (rotating refresh tokens, TOTP MFA) · Redis · WebSocket/STOMP · OpenAPI · Testcontainers. Modular monolith with a transactional outbox, an immutable double-entry ledger and reconciliation.

> **Read this first — what is real and what is simulated.**
> * **No real money moves.** The only payment provider is a *simulated* one for dev/test. No real PSP (Stripe, Flutterwave, MTN MoMo, Airtel Money…) is integrated: **Mobile Money was designed for (Rwanda-first) but never tested against a real provider**, and no adapter exists. In `prod` the app refuses to start with simulated payments enabled, so groups cannot lock in production until a real `PaymentProvider` is implemented. See [docs/PAYMENT_FLOW.md](docs/PAYMENT_FLOW.md) and [docs/RWANDA_PAYMENTS.md](docs/RWANDA_PAYMENTS.md).
> * **Not production-ready, and not externally audited.** The BHM-1 hardening (outbox, workers, ledger, recovery, MFA, indexes) is tested here; see [docs/DEVELOPMENT_STATUS.md](docs/DEVELOPMENT_STATUS.md) and [docs/SECURITY_REVIEW_BHM1.md](docs/SECURITY_REVIEW_BHM1.md) for what that does and does not show.
> * **No retailer is ever bought from automatically.** Product pages are fetched (SSRF-guarded, robots-aware) and parsed generically (JSON-LD / microdata / OpenGraph / HTML). Purchasing from the supplier is a **manual** or **simulated** step; real supplier/retailer APIs are not implemented. See [docs/ECOMMERCE_INTEGRATIONS.md](docs/ECOMMERCE_INTEGRATIONS.md).
> * E-mail goes to an in-memory outbox unless SMTP is configured.
>
> Full matrix: [docs/DEVELOPMENT_STATUS.md](docs/DEVELOPMENT_STATUS.md).

## Web app
Run the whole demo (database, API, synthetic data, web app) with `./demo/start-demo.sh`, then open http://localhost:3000. See [docs/FRONTEND.md](docs/FRONTEND.md) and the [video script](docs/DEMO_VIDEO_SCRIPT.md).

## Run it (Docker)
```bash
cp .env.example .env            # dev-only placeholder secrets; edit if you like
docker compose up --build
```
| | |
|---|---|
| API | <http://localhost:8080/api/v1> |
| **Swagger UI** | <http://localhost:8080/swagger-ui.html> (spec: `/v3/api-docs`) |
| Health | <http://localhost:8080/actuator/health> |
| Dev mail outbox | <http://localhost:8080/api/v1/dev/emails> (dev profile only) |

The `dev` profile seeds demo accounts — `admin@`, `organizer@`, `supplier@`, `alice@`, `bob@` `demo.bulkmate.local`, password `DevPassword-123` — plus a product with a store listing and an open demo group with two commitments (categories come from migration V6). **These do not exist in `prod`.**

## Run it (no Docker)
Needs Java 21, PostgreSQL 16 and (optionally) Redis 7.
```bash
export DATABASE_URL=jdbc:postgresql://localhost:5432/bulkmate DATABASE_USER=bulkmate DATABASE_PASSWORD=...
./gradlew bootRun --args='--spring.profiles.active=dev'
```

## Try the whole flow in five minutes (dev profile, curl or Swagger)
1. `POST /auth/login` as `organizer@demo.bulkmate.local` → access token.
2. `POST /groups` (product variant, price tiers, target, deadline) → `POST /groups/{id}/publish`.
3. Log in as `alice@` / `bob@` → `POST /groups/{id}/commitments`.
4. When the target is met the group goes `TARGET_REACHED`; per its lock policy it then locks on target, at the deadline, or when the organizer calls `POST /groups/{id}/lock` → each member gets a payment intent.
5. Pay each intent with `POST /payments/intents/{id}/simulate {"outcome":"SUCCESS"}` (simulated; no money). Payment requests are created by background workers a moment after the lock, so the intent shows `CREATED` for a few seconds, then `PENDING`.
6. All paid → `FUNDED`; an admin creates a manual purchase order (`POST /admin/groups/{id}/purchase-orders`) or a supplier's quote was accepted earlier → supplier confirms (`POST /purchase-orders/{id}/confirm`) → orders are allocated → `ship` → `deliver` → group `COMPLETED`.

The automated test `GroupFlowIT.twentyStepWorkflow…` executes this exact path and the failure paths (target missed, expiry, cancel, payment failure, partial payment, duplicate webhook, supplier failure, short supply).

## Tests and build
```bash
./gradlew build                 # compile + all tests (needs Docker for Testcontainers)
./gradlew test --tests 'com.bulkmate.groups.*'
```
Load and failure testing, query counts and the exact reproduction commands are in [docs/LOAD_TESTING.md](docs/LOAD_TESTING.md) and [docs/PERFORMANCE.md](docs/PERFORMANCE.md).
Integration tests start real PostgreSQL 16 and Redis 7 containers (one shared pair per run). On Colima/Rancher set
`DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`.

## Layout
```
src/main/java/com/bulkmate/
  identity/        auth, JWT, refresh rotation, security config, rate-limit wiring, startup guards
  users/           profile, addresses, notification preferences
  catalog/         products, variants, listings, categories
  ecommerce/       URL guard (SSRF), safe fetcher, robots, parsers, provider registry
  productmatching/ cross-store product matching
  groups/          group aggregate, state machine, lifecycle + deadline processing
  commitments/     joining / changing / withdrawing
  pricing/         tiered pricing engine, platform fee
  payments/        provider SPIs, simulated provider, intent state machine, attempts, webhooks, async refunds
  outbox/          transactional outbox, workers, retry/dead letters, metrics
  ledger/          immutable double-entry ledger, settlements, reconciliation
  market/          Rwanda-first settings: MSISDN normalizer, delivery zones
  suppliers/       suppliers, listings, quotes, purchase orders, supplier providers
  orders/          orders, allocation (largest remainder), shipments, exceptions, disputes
  notifications/   in-app feed, WebSocket push, e-mail
  reviews/         supplier reviews
  administration/  admin APIs, fraud flags, audit log
  analytics/       admin aggregates
  common/          money, errors, idempotency, rate limit, request id, events, logging redaction
  dev/             dev-only: seeder, mail outbox endpoint
src/main/resources/db/migration/   V1..V12 Flyway migrations (no Hibernate auto-DDL)
loadtest/                          k6 scenarios, seed scripts, invariant SQL, EXPLAIN scripts
src/test/java/                     unit + Testcontainers integration tests
docs/                              see below
```

## Documentation
| Doc | Contents |
|---|---|
| [ARCHITECTURE](docs/ARCHITECTURE.md) | modules, locking order, events, key decisions |
| [DATABASE](docs/DATABASE.md) | schema, constraints, triggers |
| [API](docs/API.md) | endpoint inventory, conventions |
| [GROUP_LIFECYCLE](docs/GROUP_LIFECYCLE.md) | 12 states, transitions, deadlines, failure paths |
| [PAYMENT_FLOW](docs/PAYMENT_FLOW.md) | commit-then-pay, intent state machine, webhooks, async refunds |
| [PAYMENT_RECOVERY](docs/PAYMENT_RECOVERY.md) | unpaid groups: policies, grace, late and duplicate money |
| [RWANDA_PAYMENTS](docs/RWANDA_PAYMENTS.md) | mobile-money readiness: what exists, what a real adapter needs |
| [OUTBOX](docs/OUTBOX.md) / [WORKERS](docs/WORKERS.md) | durable side effects, claiming, retry, dead letters, worker lifecycle |
| [FINANCIAL_LEDGER](docs/FINANCIAL_LEDGER.md) | double-entry ledger, reconciliation, settlements |
| [OPERATIONS](docs/OPERATIONS.md) | running, health/metrics, runbooks, backup/restore, upgrade/rollback |
| [PERFORMANCE](docs/PERFORMANCE.md) / [LOAD_TESTING](docs/LOAD_TESTING.md) | N+1 fixes, EXPLAIN evidence, indexes, load and concurrency results |
| [SECURITY_REVIEW_BHM1](docs/SECURITY_REVIEW_BHM1.md) | hardening review, findings, residual risks (not an external audit) |
| [ECOMMERCE_INTEGRATIONS](docs/ECOMMERCE_INTEGRATIONS.md) | what extraction can and cannot do; SSRF defences |
| [SECURITY](docs/SECURITY.md) | threat model, controls, secrets |
| [DEPLOYMENT](docs/DEPLOYMENT.md) | configuration reference, production checklist |
| [DEVELOPMENT_STATUS](docs/DEVELOPMENT_STATUS.md) | implemented / simulated / needs credentials / not implemented; limitations |

## Rules this codebase holds itself to
No secrets in the repo (`.env.example` holds placeholders; `prod` refuses `dev-only` values) · money is `BigDecimal` end to end · every schema change is a forward-only Flyway migration · only `GroupLifecycleService` changes a group's status · only `PaymentStateService` changes a payment's status · no provider call inside a database transaction (outbox) · payment, refund and webhook handling is idempotent · the ledger is append-only and balanced · nothing logs passwords, tokens or card data.
