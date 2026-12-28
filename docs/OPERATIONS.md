# Operations runbook

For the people who run BulkMate. Everything here was written against the code in this repository; where a step was **not** exercised end to end it says so.
Related: `DEPLOYMENT.md` (first deployment), `OUTBOX.md`, `WORKERS.md`, `PAYMENT_RECOVERY.md`, `FINANCIAL_LEDGER.md`, `SECURITY_REVIEW_BHM1.md`.

## 1. Running it

| Task | Command |
|---|---|
| Local stack (dev profile, simulated payments, demo data) | `cp .env.example .env && docker compose up --build` |
| Stop gracefully | `docker compose stop` (waits up to 45 s: the app stops claiming outbox events, lets running handlers finish and drains HTTP requests) |
| Production | `SPRING_PROFILES_ACTIVE=prod` with the variables of `.env.production.example`; the process **refuses to start** with unsafe settings (see `StartupGuards`) |

Production start-up refuses: simulated payments or suppliers enabled, dev endpoints/seed on, a trusted-hosts SSRF allow-list, a JWT secret or MFA key containing `dev-only`, bcrypt strength below 10, `REQUIRE_ADMIN_MFA=false`, an MFA key shorter than 32 characters, and any enabled payment provider that is not in production mode, lacks https URLs or lacks credentials.

### Configuration that matters operationally

| Variable | Default | Meaning |
|---|---|---|
| `DB_POOL_SIZE` | 20 | HikariCP maximum. Web requests **and** outbox workers share it. Keep (instances x pool) below PostgreSQL `max_connections` minus headroom for admin tools. |
| `OUTBOX_WORKER_ENABLED` | true | `false` on instances that should only serve HTTP. Run the worker on at least one instance. |
| `OUTBOX_CONCURRENCY` | 4 | Events handled in parallel per instance. |
| `PAYMENT_RECOVERY_POLICY` | `ALL_OR_REFUND` | What happens to a group whose payments are incomplete at the deadline. See `PAYMENT_RECOVERY.md`. |
| `PAYMENT_RECOVERY_GRACE` | `0s` | In-flight payments may still land this long after the deadline. |
| `REQUIRE_ADMIN_MFA` | false (dev) / **must be true in prod** | `/api/v1/admin/**` and `/actuator/**` need an MFA-verified admin session. |
| `MFA_ENCRYPTION_KEY` | dev value | Encrypts TOTP secrets at rest. **Losing it makes enrolled secrets unreadable** (admins must re-enrol; reset with `DELETE /api/v1/admin/users/{id}/mfa`, SUPER_ADMIN). Keep it in the secret manager next to `JWT_SECRET`. |
| `MARKET_COUNTRY` / `MARKET_CURRENCY` / `MARKET_TIMEZONE` | RW / RWF / Africa/Kigali | Launch market. Nothing in the domain logic is hard-coded to them. |
| `APP_MEM_LIMIT` (compose) | 1g | Container limit; the JVM heap is 75 % of it. |

Settings that can be changed at run time without a deploy (`PUT /api/v1/admin/settings/{key}`, audited): platform fee, `payments.max_attempts` (5), `payments.refund_stuck_minutes` (60), `groups.max_duration_days`, `pricing.require_supplier_quote`.

## 2. Health, metrics, logs

**Health** (public, no details, nothing internal is leaked):

* `GET /actuator/health/liveness` - the process is up. Used by the Docker `HEALTHCHECK`. It deliberately does not look at PostgreSQL, so a database outage does not make the orchestrator kill healthy app containers.
* `GET /actuator/health/readiness` - ready for traffic: application state + PostgreSQL + the outbox worker heartbeat (`DOWN` when the worker has not ticked for a long time; `UP` when the worker is disabled on this instance). Use this for load-balancer routing. Redis is not part of readiness: rate limiting degrades to a per-instance window instead (`RedisRateLimiterOutageTest`).

**Metrics** (Micrometer; `GET /actuator/metrics`, `GET /actuator/prometheus`). These endpoints need an **ADMIN/SUPER_ADMIN access token (and an MFA-verified session when `REQUIRE_ADMIN_MFA=true`)**. Admin access tokens last at most 10 minutes, so a stock Prometheus cannot scrape them directly. **Not implemented:** a separate unauthenticated management port or a scrape credential. Until that exists, scrape through a sidecar/proxy that you control and that is not reachable from outside, or read the same numbers from `GET /api/v1/admin/outbox/stats` and `GET /api/v1/admin/analytics/overview`.

| Metric | Use |
|---|---|
| `http.server.requests` (histogram, SLO buckets) | latency and 5xx rate |
| `hikaricp.connections.*` | pool saturation: alert on `pending > 0` for more than a minute |
| `bulkmate.outbox.events{status}` | queue depth per status; alert on `DEAD_LETTER > 0` |
| `bulkmate.outbox.oldest.waiting.age.seconds` | how late the oldest due event is; alert above a few minutes |
| `bulkmate.outbox.processed{type,outcome}`, `bulkmate.outbox.handler{type,outcome}`, `bulkmate.outbox.lease.recovered{type}` | throughput, handler latency, crashed-worker recoveries |
| `bulkmate.payment.intents{status}`, `bulkmate.payment.transitions`, `bulkmate.payment.confirmation` | payment funnel and time to confirmation |
| `bulkmate.refunds.pending`, `bulkmate.refund.processing` | refunds waiting for a provider |
| `bulkmate.webhooks{outcome}`, `bulkmate.webhook.processing` | callbacks by outcome (`invalid_signature`, duplicates, ...) |
| `bulkmate.groups{status}`, `bulkmate.groups.finished{outcome}` | group pipeline |
| `bulkmate.reconciliation.discrepancies{...}` | open discrepancies; alert on any HIGH |
| `bulkmate.security.events{type}` | logins failed/locked, refresh-token reuse, IP spray, MFA events |

**Logs**: prod writes one JSON object per line (logstash layout) with `requestId` (the `X-Request-Id` header, generated when absent, returned to the caller). A redaction layer masks bearer tokens, passwords, JWTs, card numbers (Luhn-valid) and `+` phone numbers. Provider secrets are never logged. Do not rely on redaction as the only control: never add code that logs request bodies.

## 3. The outbox (day to day)

All side effects that leave the database (provider calls, supplier calls, e-mail, notifications, reconciliation) are rows in `outbox_events`, written in the same transaction as the business change. Delivery is at-least-once; handlers are idempotent.

```
GET  /api/v1/admin/outbox/stats                 counts per status + age of the oldest waiting event
GET  /api/v1/admin/outbox?status=DEAD_LETTER&type=REFUND_INITIATE&page=0&size=20
POST /api/v1/admin/outbox/{id}/replay           re-queue one dead-lettered event (audited)
POST /api/v1/admin/outbox/replay-dead-letters?type=PAYMENT_INITIATE
```

| Symptom | Likely cause | Action |
|---|---|---|
| `oldest.waiting.age` growing, `PENDING` growing | worker not running (check readiness), or handlers slower than arrival | check `bulkmate.outbox.handler` latency; raise `OUTBOX_CONCURRENCY` and the pool size together |
| many `RETRY` for one type | the outside system is down or rate limiting | nothing to do: events back off exponentially with jitter and finish when it recovers. Check the provider status. |
| `DEAD_LETTER > 0` | a permanent error, or the retries ran out | read `last_error` / `last_error_detail` in `GET /outbox?status=DEAD_LETTER`, fix the cause, then replay. For `PAYMENT_INITIATE` / `REFUND_INITIATE` a replay is safe: the provider call carries the same idempotency key. |
| `PROCESSING` stuck | a worker died mid-handler | nothing: when the 2-minute lease expires another worker re-claims it (`lease.recovered` counts these) |
| events of an unknown newer `schema_version` | a newer release enqueued them and an older instance is still running | finish the roll-out; they are parked, not lost |

Completed events are purged after 14 days (`bulkmate.outbox.completed-retention`).

## 4. Money: reconciliation, refunds, settlements

* A scheduled task (every 5 minutes, one per bucket however many instances run) queues payment status checks for intents stuck without a callback and runs the ledger checks. Run it by hand: `POST /api/v1/admin/reconciliation/run` and `POST /api/v1/admin/payments/reconcile`.
* Findings are `reconciliation_discrepancies` (`GET /api/v1/admin/reconciliation/discrepancies?status=OPEN`). `POST .../{id}/acknowledge` (ADMIN) means "someone is looking"; `POST .../{id}/resolve` (SUPER_ADMIN) closes it with a note. Neither changes any money record; **corrections are new compensating journals, never edits** (the database refuses UPDATE/DELETE/TRUNCATE on the ledger).
* **Refund failed** (`REFUND_FAILED`, HIGH): the provider refused. Fix the cause (wallet closed, provider limit, ...), then `POST /api/v1/admin/refunds/{id}/retry`. The participant has **not** been paid back until the refund shows `SUCCEEDED`.
* **Refund stuck** (`REFUND_STUCK`): pending more than `payments.refund_stuck_minutes`. Look at the `REFUND_INITIATE` outbox event for it.
* **Provider settlement**: record what the provider statement says with `POST /api/v1/admin/settlements` (SUPER_ADMIN): gross, fee, net, reference. That is what moves money from "collected" (`PROVIDER_CLEARING`) to "available" (`PLATFORM_BANK`) and books the fee. Duplicate references and amounts above what was collected are refused. There is no automatic statement import.
* Simulated money is flagged `simulated` on every transaction, refund and journal, and never mixed up with real figures in `GET /api/v1/admin/ledger/balances`.

## 5. Group payment recovery

Group status is unchanged (`PAYMENT_PENDING`); the recovery state is separate (`buying_groups.recovery_state`, `payment_extensions`, `recovery_deadline`). Look at `GET /api/v1/groups/{id}` or the table directly. Policies (`PAYMENT_RECOVERY_POLICY`): `ALL_OR_REFUND` (default), `WAIT_AND_RETRY` (bounded extensions), `SHRINK_IF_REPRICED` (only with every affected participant's consent; if any amount would rise, the group falls back to refund - **top-up payments are not implemented**). Nobody is charged a second time without their own action. `POST /api/v1/admin/sweep` runs the deadline sweeps by hand (they also run on a schedule).

## 6. Backup and restore

State lives in **PostgreSQL**. Redis only holds rate-limit counters and can be lost freely. Back up, separately from the database: `JWT_SECRET`, `MFA_ENCRYPTION_KEY` and provider credentials (secret manager).

```bash
# Backup (logical, consistent snapshot, compressed; safe while the app runs)
docker compose exec -T postgres pg_dump -U bulkmate -d bulkmate -Fc -f /tmp/bulkmate.dump
docker compose cp postgres:/tmp/bulkmate.dump ./backups/bulkmate-$(date +%F).dump && docker compose exec -T postgres rm /tmp/bulkmate.dump

# Restore into an EMPTY database (never over a live one)
docker compose stop app
docker compose exec -T postgres psql -U bulkmate -d postgres -c 'DROP DATABASE IF EXISTS bulkmate_restore' -c 'CREATE DATABASE bulkmate_restore'
docker compose cp ./backups/bulkmate-2026-12-24.dump postgres:/tmp/restore.dump
docker compose exec -T postgres pg_restore -U bulkmate -d bulkmate_restore --no-owner /tmp/restore.dump
# check it (row counts, SELECT max(version) FROM flyway_schema_history), then point DATABASE_URL at it or rename databases, then start the app
```

* The commands above are standard `pg_dump`/`pg_restore`; **a full restore drill was not run in this build session** (the smoke test covers start-up on a fresh database). Run one before relying on them.
* Point-in-time recovery needs WAL archiving, which this repository does not configure. With daily dumps the worst case is a day of data. For the money tables that is not acceptable in production: use your provider's managed PostgreSQL backups with PITR.
* After a restore, the outbox may contain events whose effect already happened (a refund sent just before the backup point, say). Handlers are idempotent and use provider idempotency keys, so replays are safe, but run `POST /api/v1/admin/payments/reconcile` and check the discrepancies.

## 7. Upgrades, migrations and rollback

* Migrations are Flyway, **forward-only**, applied automatically at start-up. Hibernate never changes the schema (`ddl-auto: validate`). Never edit an applied migration (Flyway refuses to start if its checksum changed).
* Upgrade procedure: (1) take and verify a backup; (2) deploy the new version; Flyway applies the pending migrations in one start-up; (3) check `GET /actuator/health/readiness` and `SELECT version, success FROM flyway_schema_history ORDER BY installed_rank`.
* **V6 -> V12 (this release) is not a rolling upgrade.** From V8 payment statuses are written as `PENDING` (previously `REQUIRES_PAYMENT`), refunds are asynchronous, and V9/V10 add the ledger. An older instance reading `PENDING` fails. Stop all old instances, then start the new version. `UpgradeFromV6IT` migrates a populated V6 database and checks the data (statuses mapped, attempts created, existing captures and refunds posted to the ledger, over-precise amounts left for reconciliation instead of being rounded).
* `V12` adds `ix_groups_created`. On a large existing table build it first without blocking writes: `CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_groups_created ON buying_groups (created_at DESC);` - the migration then does nothing.
* **Rollback = restore the pre-upgrade backup** (and lose what happened since). There are no down-migrations, by design: the ledger is append-only and a half-reverted money schema is worse than a restore. Going back to old application code on the new schema does not work.
* A change that must be reversible should be shipped in two releases (add, then remove after the new code has been live).

## 8. Incident cheat sheet

| Situation | What happens by itself | What you do |
|---|---|---|
| Payment provider down | initiation/refund events retry with backoff; participants see their payment as not started; groups keep waiting inside the payment window | watch `DEAD_LETTER`; if the outage outlasts the window, groups follow the recovery policy (default: everyone refunded once the provider is back) |
| Callback never arrives | the scheduled reconciliation polls the provider (`PAYMENT_VERIFY`) and confirms a terminal result | `POST /api/v1/admin/payments/reconcile` to speed it up |
| PostgreSQL restarts / fails over | pooled connections are dropped and re-created; the worker resumes; leases of interrupted events expire and they are re-claimed (`DatabaseOutageIT` kills every connection repeatedly) | confirm readiness is `UP`, check for discrepancies |
| Redis down | rate limiting falls back to a per-instance window | restore Redis; nothing else depends on it |
| Worker instance killed | its in-flight events are re-claimed after the lease (2 min) | none |
| A secret leaked | - | rotate `JWT_SECRET` (all sessions end), `MFA_ENCRYPTION_KEY` (admins re-enrol), provider credentials; review `GET /api/v1/admin/audit-logs` and the `SECURITY` log |
| Suspected account takeover | lockout after 5 failed logins; refresh-token reuse revokes the whole token family and logs `REFRESH_TOKEN_REUSE_DETECTED` | suspend the user (`POST /api/v1/admin/users/{id}/suspend`), reset MFA if needed |

## 9. Load testing

See `LOAD_TESTING.md`. It runs only against a local throw-away stack and never against production.
