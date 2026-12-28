# Background workers

Two kinds of background work exist, both safe to run on several application instances at once:

1. **Outbox worker** (`OutboxWorker`) - performs the durable side effects.
2. **Schedulers** (`GroupScheduler`) - time-driven transitions. They re-check state under the group row lock, so duplicates are harmless. Reconciliation is *not* done inline any more: the scheduler only enqueues a `RECONCILIATION_RUN` outbox event (dedupe key per 5-minute bucket), so it gets retries, metrics and a dead letter like everything else.

## Outbox worker

| Setting (`bulkmate.outbox.*`) | Default | Meaning |
|---|---|---|
| `worker-enabled` | `true` | master switch (tests turn it off and drain explicitly) |
| `poll-interval` | `1s` | how often an idle worker looks for work; while events are waiting it claims again as soon as a handler slot is free (up to 5 s per tick), so throughput is not capped at `concurrency` / `poll-interval` |
| `batch-size` | `20` | most events claimed per poll |
| `concurrency` | `4` | handler threads = most events in flight |
| `lease` | `2m` | claimed-but-unfinished events are re-claimed after this |
| `handler-timeout` | `60s` | a handler running longer is interrupted and retried; keep it **below** `lease` |
| `shutdown-grace` | `20s` | time given to running handlers on shutdown |
| `completed-retention` | `14d` | completed rows older than this are deleted (1000 per sweep) |
| `max-tick-gap` | `30s` | health: the poll loop must tick at least this often |
| `default-policy`, `policies.<TYPE>` | 8 attempts, 5 s base, 15 m cap, 20 % jitter | per event type retry policy |

**Throughput.** Measured on the load-test stack: 4 events/s when the worker still made one claim per poll (found by the load test and fixed), about 196 events/s for cheap in-app notification handlers after the fix (`LOAD_TESTING.md`). Handlers that call a provider are bounded by `concurrency` / call latency.

**Backpressure.** The worker never claims more than it has free handler slots (a semaphore sized to `concurrency`), so the thread count and the number of leased rows are bounded; a backlog stays in PostgreSQL, not in memory.

**Timeouts.** Provider HTTP calls use `payments.request-timeout`; a watchdog interrupts any handler that outlives `handler-timeout`.

**Graceful shutdown.** `SmartLifecycle`: on SIGTERM the worker stops claiming, waits up to `shutdown-grace` for running handlers, then interrupts. Whatever was cut short keeps its lease and is re-claimed after expiry by this or another instance. Compose gives the container `stop_grace_period` larger than `shutdown-grace`.

**Recovery matrix** (what happens, and how it is covered):

| Failure | Result |
|---|---|
| Application crashes after commit, before the worker ran | row is `PENDING`; next start runs it |
| Worker crashes mid-handler | lease expires, event re-claimed (`LEASE_EXPIRED`), handler is idempotent |
| Worker paused past its lease (GC, laptop sleep) | another worker takes over; the late worker's result is rejected by the fencing check |
| PostgreSQL unavailable | polling logs a warning and continues; the event is not lost because it is in PostgreSQL; handlers that cannot record a result leave the lease to expire |
| Redis unavailable | no effect on delivery (rate limiting follows its own fail-open/closed rules, unchanged) |
| Provider timeout / 5xx / 429 / DNS failure | retryable → backoff with jitter → eventual dead letter + alert |
| Provider says "rejected" | permanent → failed attempt, no retry storm |
| Handler throws on every attempt | dead letter after `max-attempts`, replayable by an admin |

## Health and metrics

* `GET /actuator/health/liveness` - process only (does not depend on the database).
* `GET /actuator/health/readiness` - includes the database and the outbox worker; details are hidden unless the caller is authorised.
* Metrics are listed in `OUTBOX.md`; `hikaricp.*` shows the connection pool, which the worker shares with the web tier.

## Sizing note

Each in-flight handler may hold one database connection for short transactions. The default pool is 20 (`DB_POOL_SIZE`), the worker uses at most `concurrency` (4), leaving the rest for requests. If you raise `concurrency`, raise the pool too. See `PERFORMANCE.md` for what was measured.
