# Deployment

## Local (Docker Compose)
```bash
cp .env.example .env            # dev-only placeholders; edit if you like
docker compose up --build       # postgres:16, redis:7, app (Spring profile "dev")
```
* API: <http://localhost:8080/api/v1> · Swagger UI: <http://localhost:8080/swagger-ui.html> · OpenAPI JSON: <http://localhost:8080/v3/api-docs>
* Health: `/actuator/health` (liveness/readiness probes at `/actuator/health/liveness|readiness`)
* The `dev` profile enables **simulated** payments and suppliers, a demo seed (`organizer@/alice@/bob@/supplier@/admin@demo.bulkmate.local`, password `DevPassword-123`), and
  `GET /api/v1/dev/emails` to read the "sent" e-mails (verification links, notifications). None of this exists under the `prod` profile.
* Host ports are configurable (`APP_HOST_PORT`, `POSTGRES_HOST_PORT`, `REDIS_HOST_PORT`); Postgres and Redis are bound to 127.0.0.1 only.

## Without Docker
Requires Java 21, PostgreSQL 16, Redis 7 (optional; rate limiting degrades to in-memory).
```bash
export DATABASE_URL=jdbc:postgresql://localhost:5432/bulkmate DATABASE_USER=bulkmate DATABASE_PASSWORD=...
export JWT_SECRET=$(openssl rand -base64 48)
./gradlew bootRun --args='--spring.profiles.active=dev'
```

## Configuration reference
| Variable | Meaning | Default |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | `dev` or `prod` | `dev` in compose |
| `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD`, `DB_POOL_SIZE` | PostgreSQL | localhost / 20 |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` | rate limiting | localhost:6379 |
| `JWT_SECRET` | HS256 key, ≥ 32 chars (required; only `dev` has a default) | — |
| `CORS_ALLOWED_ORIGINS`, `PUBLIC_BASE_URL` | browser origin allow-list; base URL used in e-mail links | `http://localhost:3000` |
| `REQUIRE_EMAIL_VERIFICATION` | gate group creation/joining on verified e-mail | `true` |
| `BOOTSTRAP_ADMIN_EMAIL`, `BOOTSTRAP_ADMIN_PASSWORD` | create the first `SUPER_ADMIN` if none exists (password ≥ 12) | empty |
| `MAIL_HOST/PORT/USERNAME/PASSWORD` | SMTP; empty host = in-memory outbox, nothing delivered | empty |
| `SIMULATED_WEBHOOK_SECRET` | HMAC key of the simulated payment provider (dev/test) | dev default |
| `FORWARD_HEADERS_STRATEGY` | `framework` only behind a trusted proxy | `none` |
| `SWAGGER_ENABLED` | expose Swagger UI / OpenAPI | `true` (dev) / `false` (prod) |
| `DEV_SEED` | load demo accounts/products (`dev` profile only) | `true` in compose |
| `PORT` | HTTP port | 8080 |
| `MFA_ENCRYPTION_KEY` | AES-256-GCM key for TOTP secrets (required in prod, ≥ 32 chars; losing it means every MFA enrolment must be reset) | dev default |
| `REQUIRE_ADMIN_MFA` | ADMIN/SUPER_ADMIN endpoints need an MFA-verified session. **Prod refuses `false`** | `false` dev |
| `OUTBOX_WORKER_ENABLED`, `OUTBOX_CONCURRENCY` | run outbox workers on this instance / threads per instance | `true` / 4 |
| `PAYMENT_RECOVERY_POLICY`, `PAYMENT_RECOVERY_GRACE` | what happens to a group whose payment window closes with unpaid participants (`PAYMENT_RECOVERY.md`) | `ALL_OR_REFUND` / `0s` |
| `PAYMENT_WEBHOOK_BASE_URL` | public https base URL providers call back to (checked by the prod guard for an enabled provider) | empty |
| `MARKET_COUNTRY`, `MARKET_CURRENCY`, `MARKET_TIMEZONE` | default market (Rwanda-first: `RW`, `RWF`, `Africa/Kigali`); nothing else is hard-coded to it | as shown |
| `APP_MEM_LIMIT` | container memory limit (compose) | `1g` |

Business rules are runtime-editable by a `SUPER_ADMIN` (`PUT /api/v1/admin/settings/{key}`): `platform.fee.percent`, `platform.fee.fixed`, `pricing.require_supplier_quote`,
`groups.default_payment_window_hours`, `groups.max_duration_days`, `payments.reconcile_after_minutes`.

## Production checklist
1. `SPRING_PROFILES_ACTIVE=prod`; secrets from a secret manager (see `.env.production.example`). The app refuses to start with dev-only switches or `dev-only` secrets.
2. **Payments**: a real `PaymentProvider` must be implemented and configured first. No MTN MoMo / Airtel Money adapter exists in this build; until one does, groups will not lock in prod (by design) — see PAYMENT_FLOW.md and RWANDA_PAYMENTS.md. Enabling a provider in configuration without an adapter does **not** make payments possible; the production guard only checks the configuration's shape (https URLs, credentials present).
3. Terminate TLS in front of the app (HSTS at the proxy); set `FORWARD_HEADERS_STRATEGY=framework` only if the proxy overwrites `X-Forwarded-For`.
4. Postgres: backups + PITR, `max_connections` ≥ pool size × instances, a dedicated least-privilege role (the app needs DDL rights only for Flyway — use a separate migration role if you split them).
5. Run ≥2 instances if you need availability: schedulers and outbox workers are safe to run concurrently (row locks, SKIP LOCKED + lease, state re-checks). Redis is shared for rate limits. Multi-instance behaviour is covered by tests that run workers and sweeps in parallel, **not** by a deployment of several app containers.
6. Monitoring: `/actuator/health/liveness` and `/readiness` (readiness includes the database and the outbox), `/actuator/metrics` and `/actuator/prometheus` (**admin token required**, so a stock Prometheus cannot scrape them without a proxy that adds the header; there is no separate management port yet). Production logs are JSON with redaction and a request id. Alert on the outbox (`bulkmate.outbox.*`: dead letters, oldest waiting age), open reconciliation discrepancies, `FAILED` refunds and stale `PAYMENT_PENDING` groups. Details: OPERATIONS.md.
7. The container runs as a non-root user, has a liveness HEALTHCHECK, `restart: unless-stopped`, SIGTERM as stop signal and a 45 s stop grace period so the outbox workers can finish their batch.
8. Back up PostgreSQL before every release (`pg_dump`/WAL archiving; **the restore procedure in OPERATIONS.md has not been drilled**). Releases that include migrations are not rolling upgrades from V6: stop, back up, deploy, and roll back by restoring the backup (OPERATIONS.md, "Upgrade and rollback").
9. Run `loadtest/` (LOAD_TESTING.md) against a copy of your infrastructure before you rely on any capacity figure; the published numbers are from one laptop VM.

## Database migrations
Flyway runs at start-up (`classpath:db/migration`, versioned `V1…V12`). Never edit an applied migration; add `V13__…sql`. Hibernate only validates the schema. Migrations are forward-only: there are no down scripts, so the rollback path is a restore (OPERATIONS.md). V7–V12 are described in DATABASE.md.
