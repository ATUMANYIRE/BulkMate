# Load, concurrency and failure testing

Everything here was run on one laptop against a local Docker stack with **simulated payments only**. The numbers describe how this build behaves on this machine. They are **not** a capacity plan and not a promise about production hardware, network, data volume or a real payment provider. Scripts, SQL and the exact commands are in `loadtest/`; nothing below is estimated.

## 1. What was run, on what

| | |
|---|---|
| Host | MacBook, Intel Core i9-9880H (8 cores / 16 threads), 16 GB RAM, macOS 26 |
| Docker | Colima (macOS Virtualization.framework) VM with **4 vCPUs and 6 GiB**. The app, PostgreSQL, Redis **and k6** all share those 4 vCPUs, so the load generator competes with the system under test |
| App container | `eclipse-temurin:21-jre-alpine`, `mem_limit` 1.5 GiB, `-XX:MaxRAMPercentage=75`, no CPU limit, Hikari pool 20, outbox worker 4 threads |
| Database | `postgres:16-alpine`, default configuration (no tuning), data on a Docker volume |
| Load generator | k6 v2.4.0 (`grafana/k6`), on the compose network |
| Build | the working tree of this repository (profile `dev`, simulated payment provider and supplier) |
| Overlay for load only (`loadtest/docker-compose.loadtest.yml`) | rate limiting **off**, e-mail verification **off**, 3 h access tokens (so 120 synthetic users can sign in once). `REQUIRE_ADMIN_MFA=false` (dev default), so the admin scenario does not include the MFA step |
| Data | catalogue of 300 variants; 120 users + 5 organizers; 60 open groups for browsing/joining. The database was **not reset between runs**, so later runs saw a larger database. At the end: 14.8 k commitments, 14.4 k notifications, 31 k outbox events, 470 payment transactions and journals |

## 2. Reproduce

```bash
cd <repo>
docker compose -p bulkmate-load -f docker-compose.yml -f loadtest/docker-compose.loadtest.yml --env-file loadtest/.env.load up -d --build
loadtest/seed.sh http://localhost:18080 bulkmate-load                   # users, catalogue, 60 groups (about 20 s; needs curl + jq)
loadtest/run.sh browse 25 30s                                           # one scenario set: <scenarios> <VUs> <duration>
loadtest/run.sh target,webhooks 50 30s                                  # groups reaching target + signed/duplicate/forged webhooks
docker compose -p bulkmate-load -f docker-compose.yml -f loadtest/docker-compose.loadtest.yml --env-file loadtest/.env.load down -v --rmi local
```

`run.sh` runs k6, samples `docker stats` every 2 s, waits (max 5 minutes) for the outbox to drain and records how long that took, then runs `loadtest/sql/invariants.sql`. Results land in `loadtest/.out/results/` (git-ignored). On Colima, mount only paths under your home directory.

## 3. Scenarios (`loadtest/k6/scenarios.js`)

| Scenario | What each virtual user does | Think time |
|---|---|---|
| `browse` | group list (random page), group detail, progress, product list, categories | 0.2-0.6 s |
| `search` | group search by title (including a no-match term) and filtered/sorted lists | 0.2-0.6 s |
| `join` | join one of the 60 open groups (idempotency key), then 50 % change quantity, 50 % withdraw | 0.1-0.4 s |
| `commitments` | join, change quantity 3x, read, withdraw, list own commitments | 0.1-0.4 s |
| `notifications` | list, unread count, occasionally mark all read | 0.2-0.6 s |
| `admin` | the four analytics endpoints, outbox stats, ledger balances (admin token) | 0.3-0.8 s |
| `target` + `webhooks` | each VU joins (quantity 4) a fresh group of 5 whose target is 20, so the last join of 5 simultaneous callers reaches the target and locks the group; then the provider "confirms" each payment: the **same signed event delivered 3 times**, a **forged signature** (must be rejected), then poll until the commitment is `PAID` | none |

A `409` (already joined, group full) is an expected answer under contention; any other unexpected status or any `5xx` counts against the run (`server_errors_5xx`, `unexpected_answers` thresholds). **The scenarios are closed-loop with think time**, so requests per second grow with the number of virtual users and are not a measurement of the maximum throughput.

## 4. Results: 10 / 25 / 50 / 100 virtual users, 30 s each

Latencies are k6's `http_req_duration` in milliseconds. "App CPU" and "DB CPU" are peaks of 2-second `docker stats` samples (100 % = one vCPU, the VM has 4). For `target+webhooks` the "duration" is the length of the whole scripted flow, which is short, so the CPU peak can miss it (the 1 % at 10 VUs is a sampling artefact).

| Scenario | VUs | Requests | req/s | avg | p50 | p95 | p99 | max | 5xx | wrong answers | App CPU | App RSS MiB | DB CPU | Invariant violations | Outbox left / time to drain |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| browse | 10 | 3170 | 104 | 15 | 8 | 34 | 137 | 695 | 0 | 0 | 317% | 425 | 24% | 0 | 0 / 0 s |
| browse | 25 | 8495 | 279 | 7 | 5 | 12 | 44 | 361 | 0 | 0 | 156% | 448 | 47% | 0 | 0 / 1 s |
| browse | 50 | 17025 | 558 | 9 | 6 | 21 | 55 | 299 | 0 | 0 | 185% | 457 | 91% | 0 | 0 / 1 s |
| browse | 100 | 22905 | 745 | 52 | 42 | 127 | 214 | 652 | 0 | 0 | 215% | 487 | 104% | 0 | 0 / 1 s |
| search | 10 | 1436 | 47 | 11 | 10 | 14 | 53 | 225 | 0 | 0 | 62% | 411 | 20% | 0 | 0 / 0 s |
| search | 25 | 3620 | 119 | 9 | 9 | 12 | 47 | 175 | 0 | 0 | 72% | 447 | 43% | 0 | 0 / 0 s |
| search | 50 | 7140 | 233 | 11 | 9 | 16 | 73 | 229 | 0 | 0 | 125% | 457 | 68% | 0 | 0 / 0 s |
| search | 100 | 13010 | 423 | 33 | 23 | 88 | 170 | 439 | 0 | 0 | 216% | 492 | 112% | 0 | 0 / 0 s |
| join | 10 | 1321 | 44 | 17 | 9 | 34 | 94 | 600 | 0 | 0 | 181% | 433 | 36% | 0 | 0 / 0 s |
| join | 25 | 4076 | 134 | 17 | 14 | 43 | 91 | 277 | 0 | 0 | 235% | 464 | 125% | 0 | 0 / 1 s |
| join | 50 | 7336 | 242 | 34 | 24 | 93 | 160 | 270 | 0 | 0 | 189% | 460 | 180% | 0 | 0 / 1 s |
| join | 100 | 8732 | 286 | 181 | 157 | 408 | 594 | 986 | 0 | 0 | 210% | 504 | 169% | 0 | 0 / 25 s |
| commitments | 10 | 2741 | 91 | 9 | 7 | 16 | 21 | 81 | 0 | 0 | 111% | 432 | 34% | 0 | 0 / 0 s |
| commitments | 25 | 7928 | 261 | 10 | 8 | 20 | 38 | 122 | 0 | 0 | 157% | 449 | 100% | 0 | 0 / 1 s |
| commitments | 50 | 13249 | 436 | 30 | 23 | 78 | 118 | 241 | 0 | 0 | 206% | 464 | 151% | 0 | 0 / 1 s |
| commitments | 100 | 11899 | 385 | 179 | 161 | 408 | 562 | 1073 | 0 | 0 | 198% | 506 | 174% | 0 | 0 / 2 s |
| notifications | 10 | 1541 | 51 | 5 | 4 | 10 | 24 | 88 | 0 | 0 | 134% | 435 | 11% | 0 | 0 / 1 s |
| notifications | 25 | 3819 | 125 | 4 | 4 | 6 | 13 | 69 | 0 | 0 | 37% | 449 | 23% | 0 | 0 / 0 s |
| notifications | 50 | 7758 | 254 | 4 | 4 | 5 | 26 | 119 | 0 | 0 | 70% | 465 | 39% | 0 | 0 / 0 s |
| notifications | 100 | 15340 | 502 | 6 | 4 | 9 | 72 | 249 | 0 | 0 | 141% | 506 | 66% | 0 | 0 / 0 s |
| admin | 10 | 3103 | 101 | 5 | 3 | 10 | 18 | 188 | 0 | 0 | 69% | 438 | 22% | 0 | 0 / 1 s |
| admin | 25 | 7849 | 255 | 4 | 3 | 9 | 16 | 196 | 0 | 0 | 64% | 450 | 52% | 0 | 0 / 0 s |
| admin | 50 | 14479 | 470 | 10 | 3 | 14 | 88 | 2022 | 0 | 0 | 172% | 469 | 361% | 0 | 0 / 0 s |
| admin | 100 | 28573 | 923 | 14 | 9 | 42 | 92 | 625 | 0 | 0 | 178% | 509 | 152% | 0 | 0 / 0 s |
| target + webhooks | 10 | 72 | 7 | 20 | 8 | 70 | 95 | 97 | 0 | 0 | 1% | 497 | 25% | 0 | 0 / 0 s |
| target + webhooks | 25 | 180 | 17 | 51 | 24 | 164 | 208 | 224 | 0 | 0 | 63% | 498 | 17% | 0 | 0 / 0 s |
| target + webhooks | 50 | 360 | 31 | 178 | 117 | 537 | 683 | 735 | 0 | 0 | 210% | 475 | 126% | 0 | 0 / 0 s |
| target + webhooks | 100 | 820 | 70 | 164 | 117 | 496 | 692 | 939 | 0 | 0 | 174% | 513 | 109% | 0 | 0 / 0 s |

How to read it:

* **No `5xx` and no wrong answer in any of the 28 runs; every invariant check (section 5) was 0 after every run.**
* Read-only scenarios stay at single-digit-to-tens of milliseconds up to 50 VUs. At 100 VUs latency rises (browse p95 127 ms, search 88 ms), and the two write-heavy scenarios (`join`, `commitments`) are about 10x slower at p95 (~400 ms) than at 25 VUs. The VM's 4 vCPUs are the likely limit: at 100 VUs the app peaks near 2 cores and PostgreSQL near 1.7, with k6 using the rest. This was **not** investigated further, so "CPU contention in the VM" is the likely reason, not a proven one.
* At 100 VUs of `join` the outbox needed 25 s after the run ended to deliver the notifications those joins created; in every other run it was empty within 2 s.
* The one slow `admin` request (2 s at 50 VUs, p99 88 ms) coincided with a DB CPU peak of 361 %; I did not find the cause.
* **Cold JVM**: the first requests after an application start are slower (JIT warm-up). The very first run of the matrix (`browse` at 10 VUs: p95 34 ms, p99 137 ms) was cold; on the rebuilt stack the first run (`browse` at 25 VUs) had p95 123 ms and the same run on the warm JVM p95 21 ms. Warm up before you compare numbers.
* After the dependency patch overrides (`SECURITY_REVIEW_BHM1.md`, S10) a short warm re-run at 25 VUs on a fresh database gave browse p95 21 ms, join 46 ms, commitments 38 ms (matrix: 12, 43, 20), no 5xx and 14/14 invariants at 0. That is within the noise of a laptop, not a controlled comparison.
* The sampled app RSS is about 410-510 MiB for the whole matrix (limit 1.5 GiB): no memory growth trend over about 30 minutes of load. This is not a soak test.

### `target + webhooks` in detail (payments under concurrency)

| VUs | Groups created / reached target | Payments confirmed `PAID` | Webhook deliveries accepted (3 per payment) | Forged signatures rejected | Time from first delivery to `PAID` (p50 / p95) |
|---|---|---|---|---|---|
| 10 | 2 / 2 | 10 | 30 | 10 | 66 / 92 ms |
| 25 | 5 / 5 | 25 | 75 | 25 | 181 / 252 ms |
| 50 | 10 / 10 | 50 | 150 | 50 | 752 / 878 ms |
| 100 | 20 / 20 | 120 (100 + 20 left over by an earlier invalid run) | 360 | 120 | 688 / 1029 ms |

(The "time to PAID" includes the 3 deliveries and a polling loop with a 250 ms step, so it is an upper bound with 250 ms resolution.)

Final state of the 98 groups that were exercised by this scenario across all runs (including earlier runs of a script with a bug, since fixed: user mapping): 90 `FUNDED` and 6 `PAYMENT_PENDING`, each with committed quantity exactly **20**, 5 participants and 5 payment intents; 2 `OPEN` with 16 of 20 (a join that failed in an invalid run). Database-wide: **470 payment transactions for 470 distinct intents, all `SUCCEEDED`, none `REJECTED`**, 470 receipt journals, 940 balanced ledger entries. Every payment was delivered three times with the same event id and produced exactly one capture; every forged signature was refused.

## 5. Correctness checks after every run (`loadtest/sql/invariants.sql`)

Every query returns the number of violating rows; all were **0** after every run, after the failure experiments in section 7, and at the end:

group counters equal the live commitments · a group never exceeds its maximum · nobody exceeds the per-user limit · one live commitment per user per group · at most one payment intent per commitment · at most one `SUCCEEDED` capture per intent · every `PAID` commitment has a paid intent · every paid intent has exactly one capture · refunds never exceed the capture · every ledger journal balances · `PROVIDER_CLEARING` equals captured minus refunded · every capture has a receipt journal · no dead letters · no unfinished outbox events.

Concurrency *inside* a JVM and database (racing joins, withdrawals, deadline sweeps, last payment vs. payment deadline, identical webhooks, parallel refunds) is also covered by `GroupConcurrencyIT` (6 tests) in the normal test suite.

## 6. Outbox backlog experiment

Worker switched off (`OUTBOX_WORKER_ENABLED=false`), 2,696 `NOTIFICATION_DELIVER` events created by real `join`/`commitments` traffic, worker switched on (container recreated, so this includes its start-up):

| Build | Drained | Time | Rate | Attempts per event |
|---|---|---|---|---|
| **Before the fix** (worker made one claim per 1 s poll): measured on a 727-event backlog left by the first matrix run | 80 events in 20 s | - | **4 events/s** (= `concurrency` / `poll-interval`) | 1 |
| **After the fix** (keeps claiming while events are waiting) | 2,696 | 13.8 s | **about 196 events/s** | 1 (`max(attempts)` = 1) |

The earlier figure was a defect found by this test, not a configuration choice: a 1,000-event burst would have taken about four minutes to deliver. It is fixed in `OutboxWorker` and covered by `OutboxWorkerIT.aBacklogIsDrainedFasterThanConcurrencyPerPollInterval` (120 events with a 1 s poll interval; fails against the old behaviour, which I confirmed). The 196/s is for these cheap in-app notification handlers; a payment-provider call that takes 500 ms would give about 8/s per worker thread (concurrency 4 -> about 32/s), by construction.

## 7. Failure experiments on the running stack (local test infrastructure only)

| Experiment | What happened |
|---|---|
| **`kill -9` of the app container during write load** (`docker kill`, 50+50 VUs of `join`/`commitments`) | At the moment of the kill 178 events were waiting and 4 were `PROCESSING`. k6 saw 12,212 failed requests while the app was down (32 s: 6 s until I started it by hand + start-up), **0 `5xx`**. After restart: **every invariant 0**; the 4 in-flight events were re-claimed when their 2-minute lease expired and completed on their second attempt; the other 178 completed normally; none dead-lettered; the outbox drained fully (92 s after the run ended, bounded by the lease). A first kill during `target+webhooks` gave the same outcome (4 in-flight events re-run on a second attempt, the 63 waiting ones completed after the restart, invariants 0) |
| **PostgreSQL container restarted during write load** (`docker restart`, same load) | 15 requests answered `500` in the first moments (errors from 16:42:35.297 to .411, about 0.1 s as seen by the application); 16 of 7,015 requests failed overall (0.22 %). The app was not restarted, the pool reconnected by itself, every invariant 0, outbox drained in 1 s. My 2-second readiness probe never saw `DOWN`, so I cannot say what readiness reports during the first second of an outage |
| Provider timeout/5xx/429/DNS/bad-signature, duplicate and late callbacks, rejected refund, unreachable supplier, DLQ and replay, Redis outage, PostgreSQL connection loss | Not repeated here. They run in the test suite (`FailureInjectionIT`, `MobileMoneyFlowIT`, `DatabaseOutageIT`, `RedisRateLimiterOutageTest`, `PaymentWebhookIT`, `OutboxIT`) against local containers and a scripted simulated provider |

Not done: `docker kill` is treated by Docker as a manual stop, so `restart: unless-stopped` did **not** bring the container back; I started it myself. A crash that exits the JVM by itself (for example an out-of-memory exit, which the image configures with `-XX:+ExitOnOutOfMemoryError`) should be restarted by the policy, but I did not exercise it. Several app instances at once were not run on the stack either (only in tests).

## 8. Defects this work found (all fixed, with tests)

1. **Scheduled ledger reconciliation never ran.** The scheduler enqueued its `RECONCILIATION_RUN` task with a null aggregate id and failed with a `NullPointerException` every five minutes; it had only ever been exercised through the admin endpoint. Found in the app log of the first load run. Fixed (`GroupScheduler`), test `OutboxWorkerIT.theSchedulersReconciliationTaskIsEnqueuedOncePerBucketAndRuns`.
2. **The outbox worker could deliver only 4 events per second** (section 6). Fixed, test above.
3. **Development log lines were not broken** (`%n` printed literally after the redaction converter, logback 1.5). Production logs are JSON and were not affected. Fixed in `logback-spring.xml`.
4. The k6 scenario scripts had two bugs of their own (user mapping between `target` and `webhooks`, VU ids are not a stable index); the runs they invalidated were repeated.

## 9. What this does not show

* Behaviour on production hardware, with a real network, managed PostgreSQL, a tuned configuration or several app instances.
* Throughput limits: the scenarios use think time and the load generator shares the CPUs; a request-rate ("open model") test was not run.
* Anything with a real payment provider, whose latency and failure modes will dominate payment throughput.
* Long soak behaviour (hours), connection-pool exhaustion, a very large database (see `PERFORMANCE.md` for the EXPLAIN work at 50 k groups / 400 k commitments, which was done without HTTP load).
* Rate limiting under load (it is off in the overlay; `RateLimitIT` covers its logic).
