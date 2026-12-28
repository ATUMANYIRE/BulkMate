# Database performance

What was measured, what was changed because of it, and what was left alone. Every number below comes from a run on the machine described in section 1; none are estimates. They show how this code behaves on one laptop, not what production will do.

## 1. How it was measured

| | |
|---|---|
| Host | Apple laptop, 16 logical CPUs, 16 GB RAM |
| Docker | Colima VM with **4 vCPUs and 6 GiB**; PostgreSQL 16 (`postgres:16-alpine`) and the app share it |
| Query counts | `QueryCountIT`: Hibernate statistics count the SQL statements one request issues, with few rows and again with many rows. `build/query-counts.txt` is written by the test. |
| Plans and timings | `EXPLAIN (ANALYZE, BUFFERS)` on a throw-away PostgreSQL 16 container loaded with synthetic data: 20,000 users, 5,000 products, **50,000 groups**, **400,000 commitments**, 500,000 notifications, 300,000 outbox events, **196,000 payment transactions with receipt journals** and 392,000 ledger entries. Scripts: `loadtest/explain/` (`seed*.sql`, `explain*.sql`; `seed.sql` takes about 3.5 minutes because of a slow correlated sub-query, the others under a minute). |

Single `EXPLAIN ANALYZE` executions are not benchmarks: they vary by tens of percent between runs (the same query was 0.14 ms and 0.76 ms on two runs), so only differences of an order of magnitude are meaningful.

## 2. N+1 queries (fixed)

The number of SQL statements a request issues must not grow with the number of rows it returns. `QueryCountIT` asserts this (allowed slack: 6 statements).

| Endpoint | Rows: few -> many | Statements before | Statements after |
|---|---|---|---|
| `GET /groups` (page of 50) | 4 -> 24 groups | 26 -> **126** | 10 -> **10** |
| `GET /commitments` (mine) | 4 -> 24 | 16 -> **76** | 7 -> **7** |
| `GET /groups/{id}/participants` | 2 -> 14 | 6 -> **18** | 4 -> **4** |
| `GET /orders` (mine) | 4 -> 24 | n/a - found by reading the code (2 queries per order), measured only after the fix | 5 -> **5** |
| `GET /suppliers/me/quotes` | 2 -> 12 | n/a - same (1 tiers query per quote) | 4 -> **4** |
| `GET /groups/{id}/quotes` | - | loaded **every supplier** in the database to look up names | one query for the suppliers that quoted |
| `GET /notifications`, `GET /products` | - | already constant (2-3 and 4) | unchanged |
| `GET /admin/analytics/{overview,groups,categories,suppliers}` | - | already one aggregate query each | unchanged |

Causes and fixes:

* The group/commitment/order/quote DTO builders fetched variant, product, listing, organizer, tiers, shared cost, fee settings and the payment intent **per row**. They now receive everything for the whole page, loaded in a fixed number of queries (`findAllById`, `IN (...)` queries for tiers, shipments, exceptions, intents). Single-item endpoints use the same code with a one-row batch, so there is one code path.
* `User` loads its roles eagerly, so loading users to read a display name issued one extra query **per user**. Names are now read with a projection (`UserRepository.names`).
* Fee settings are read once per page, not once per row. Nothing is cached: group and money state is always read from PostgreSQL.

## 3. Indexes (one added, on evidence)

`EXPLAIN ANALYZE` at the data volume above, before and after:

| Query | Plan before | Time before | Plan after | Time after |
|---|---|---|---|---|
| Default public group list `WHERE status <> 'DRAFT' ORDER BY created_at DESC, id LIMIT 20` | sequential scan of 50,000 rows + top-N sort | **78.8 ms** | index scan on `ix_groups_created` (V12) | **0.76 ms** (0.14 ms warm) |
| The same with a common title term (`lower(title) LIKE '%sugar%'`) | seq scan | 95.0 ms | index scan, stops after 20 hits | 1.3 ms |
| Groups `status = 'OPEN' ORDER BY deadline LIMIT 20` | `ix_groups_status_deadline` | 0.13 ms | unchanged | - |
| My commitments / notifications (page of 20, user with the most rows) | `ix_commitments_user`, `ix_notifications_user` | 0.12 ms / 0.21 ms | unchanged | - |
| Scheduler: groups past their deadline / payment deadline | `ix_groups_status_deadline`, `ix_groups_payment_deadline` | 2.2 ms / 0.7 ms | unchanged | - |
| Outbox claim (`FOR UPDATE SKIP LOCKED`, due or expired lease) | bitmap-or of `ix_outbox_due` and `ix_outbox_lease` | 2.1 ms | unchanged | - |

Added: **V12 `ix_groups_created ON buying_groups (created_at DESC)`**. Nothing else was added because nothing else showed a problem.

Looked at and **not** changed (with the reason):

* *Title search with a term that matches nothing* still scans the table (37 ms at 50,000 groups). A trigram index (`pg_trgm`) would fix it but adds an extension requirement to every deployment; revisit above a few hundred thousand groups.
* *`GET /admin/analytics/overview`* contains `count(DISTINCT user_id)` over live commitments: 257-447 ms at 400,000 commitments. Admin-only and cheap to cache by hand if it ever matters.
* *Outbox status counts* (`SELECT status, count(*) ... GROUP BY status`, read at most every 5 s per instance for the metrics gauges and the health check): 40-60 ms at 300,000 retained events. An index on `status` halves it (25 ms) but costs every outbox write; the retention purge (14 days) is what bounds it. Lower `bulkmate.outbox.completed-retention` if the table gets large.
* *Ledger reconciliation* (every 5 minutes) does three checks that read the whole table: missing receipts 411 ms, the balance sweep over all `ledger_entries` 616 ms, account balances 126 ms at 196,000 payments / 392,000 entries. They grow linearly with history (about 1.1 s of database time every 5 minutes at that size). A time-windowed version was tried: it only paid off when the window is much smaller than the history, so it was **not** added; there is a `shortcut:` comment in `LedgerReconciliationService`. Bound the sweep to recent journals once the ledger holds millions of rows.
* *Payment status polling candidates* (`status IN (...) AND created_at <= ...`): a parallel sequential scan, 35 ms at 196,000 intents, every 5 minutes.
* *`mine=true` group list* (groups I joined or organize): hashed sub-plan + scan, 12 ms at 50,000 groups.

## 4. Pagination and limits

Every list endpoint is paged. Page size is capped in code (`size` is clamped; the admin outbox and ledger lists to 100, others through Spring's `max-page-size`), sort keys are whitelisted (`SortGuard`) so a client cannot ask for an unindexed or arbitrary sort, and the only unbounded read that existed (`suppliers.findAll()` for quote names) was removed.

## 5. Connection pool

HikariCP (`application.yml`), all values in milliseconds as Hikari requires: `maximum-pool-size` 20 (`DB_POOL_SIZE`), `minimum-idle` 5, `connection-timeout` 5,000 (fail fast: a saturated pool answers an error in 5 s instead of queueing requests for the 30 s default), `max-lifetime` 25 min (below typical proxy/server idle limits), `keepalive-time` 5 min, `leak-detection-threshold` 30 s. The outbox workers (default 4 per instance) and web requests share the pool. Open-in-view is off, so a connection is held only for the duration of a transaction, and **no outside HTTP call happens inside a transaction** (that is the point of the outbox), so slow providers cannot exhaust the pool.

Load results are in `LOAD_TESTING.md`. Pool utilisation (`hikaricp.connections.*`) was **not** recorded during those runs, so the pool size of 20 is a reasoned default, not a tuned value.

## 6. Reproducing

```bash
./gradlew test --tests '*QueryCountIT'                 # statement counts -> build/query-counts.txt
docker run -d --name explain-pg -e POSTGRES_PASSWORD=x -e POSTGRES_DB=bulk postgres:16-alpine
for f in $(ls src/main/resources/db/migration/V*.sql | sort -V); do docker exec -i explain-pg psql -q -v ON_ERROR_STOP=1 -U postgres -d bulk < $f; done
for f in seed seed2 seed3; do docker exec -i explain-pg psql -q -v ON_ERROR_STOP=1 -U postgres -d bulk < loadtest/explain/$f.sql; done
docker exec -i explain-pg psql -U postgres -d bulk < loadtest/explain/explain.sql   # explain2.sql for payments/ledger
docker rm -f explain-pg
```

(`explain.sql` reads one user id with a psql back-tick; run the per-user queries by hand if your shell cannot.)
