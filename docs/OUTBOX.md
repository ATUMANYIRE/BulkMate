# Transactional outbox

Every side effect that leaves the database (calling a payment provider, a supplier, SMTP, pushing a notification) is first written as a row in `outbox_events` **in the same PostgreSQL transaction as the business change that caused it**, and performed later by a worker. PostgreSQL is the source of truth: Redis is not involved in delivery.

* Commit ⇒ the event exists. Roll back ⇒ it never existed (tested: a rolled-back business transaction leaves no event).
* **No HTTP call is made while a database transaction is open.** Handlers run with no transaction; they open short transactions of their own (group row lock first) to record results.
* Delivery is **at-least-once**; every handler is idempotent, so a crash after the effect but before `COMPLETED` only repeats it harmlessly.

## Table `outbox_events` (migration V7)

| Column | Meaning |
|---|---|
| `id` | event id |
| `event_type`, `schema_version` | what to do, and which payload schema (see below) |
| `aggregate_type`, `aggregate_id` | what it is about (e.g. `PaymentIntent`, id) |
| `payload` (jsonb) | identifiers and small scalars only; no secrets, no MSISDN, no e-mail addresses |
| `status` | `PENDING`, `PROCESSING`, `COMPLETED`, `RETRY`, `DEAD_LETTER` |
| `attempts`, `last_attempt_at` | incremented on every claim; also the fencing token |
| `available_at` | not before this time (retry backoff, delayed events) |
| `locked_by`, `lease_expires_at` | the worker that holds it and when its claim expires |
| `last_error`, `last_error_detail` | classification (`UNEXPECTED_…`, `LEASE_EXPIRED`, `MAX_ATTEMPTS`, provider code…) and a **redacted**, length-limited message |
| `processed_at` | when it completed |
| `correlation_id` | the HTTP request id that caused it; restored in the log context when it runs |
| `dedupe_key` | partial unique index: the same business fact is enqueued once (`ON CONFLICT DO NOTHING`) |

Indexes are partial (due, leased, dead, completed) so the hot queries stay small. A CHECK constraint requires a lease on every `PROCESSING` row.

## Claiming

One statement, no open transaction:

```sql
WITH picked AS (SELECT id FROM outbox_events
                WHERE (status IN ('PENDING','RETRY') AND available_at <= :now) OR (status = 'PROCESSING' AND lease_expires_at <= :now)
                ORDER BY available_at, created_at LIMIT :n FOR UPDATE SKIP LOCKED)
UPDATE outbox_events SET status='PROCESSING', locked_by=:w, lease_expires_at=:now+lease, attempts=attempts+1 ... RETURNING ...
```

`SKIP LOCKED` means workers (threads or application instances) never receive the same row, and a slow row never blocks the rest. A `PROCESSING` row whose lease expired (its worker crashed) is claimed again and tagged `LEASE_EXPIRED`.

**Fencing.** Completing, retrying or dead-lettering matches `status='PROCESSING' AND attempts=<the attempt I was given>`. A worker that was paused past its lease and wakes up after another worker took over cannot overwrite the newer outcome (tested).

## Retry, backoff, dead letter

Per event type (`bulkmate.outbox.policies.<TYPE>`, defaults under `default-policy`):

* delay after attempt *n* = `base-delay · 2^(n-1)`, capped at `max-delay`, then ± `jitter` (default 20 %). Jitter stops synchronized retries from hammering a recovering provider.
* `max-attempts` (default 8). After that, or immediately for a **permanent** failure, the event becomes `DEAD_LETTER`.
* Failure classification: `OutboxException.retryable(...)` / `.permanent(...)`; an `ApiException` (a business-rule violation) is permanent; anything else is retryable. Dead-lettered with `NO_HANDLER` or `UNSUPPORTED_SCHEMA` when a build cannot handle the row.
* A poison event only delays itself: it is retried on its own schedule and then parked, and does not block other events (tested).

## Replay (manual)

* `GET  /api/v1/admin/outbox?status=DEAD_LETTER&type=…` - list (no payloads are returned).
* `GET  /api/v1/admin/outbox/stats` - counts per status, oldest waiting age.
* `POST /api/v1/admin/outbox/{id}/replay` - one dead letter back to `PENDING` with attempts reset. Audited as `OUTBOX_EVENT_REPLAYED`.
* `POST /api/v1/admin/outbox/replay-dead-letters` - up to 100 at once.

Replay only works on `DEAD_LETTER` rows. Because handlers are idempotent, replaying an event whose effect already happened is safe.

## Event types and what they do

| Type | Enqueued by | Handler does |
|---|---|---|
| `PAYMENT_INITIATE` | group lock (non-mobile-money providers) or `POST /payments/intents/{id}/pay` | asks the provider to start collecting (idempotent on the attempt's merchant reference) |
| `PAYMENT_VERIFY` | reconciliation, one per stale intent per hour | asks the provider for the terminal state and applies it exactly like a callback |
| `REFUND_INITIATE` | `RefundService` | calls the provider, then records result + ledger posting |
| `SUPPLIER_QUOTE_REQUEST` | `POST /groups/{id}/quote-requests` | notifies each supplier that lists the variant |
| `PURCHASE_ORDER_SUBMIT` | procurement, only for providers that are `deferred()` (the simulated supplier) | submits to the supplier, applies the outcome under the group lock |
| `SUPPLIER_STATUS_UPDATE` | purchase recorded / failed | tells the supplier |
| `EMAIL_SEND` | `NotificationService.notify` | sends the e-mail; skipped if already sent (`email_sent_at`) |
| `NOTIFICATION_DELIVER` | every domain event that reaches users | creates in-app notifications and pushes over WebSocket |
| `ORDER_TRACKING_UPDATE` | dispatched / ready for pickup / delivered | updates tracking and notifies |
| `RECONCILIATION_RUN` | scheduler, one per 5-minute bucket | queues stale payment checks and runs the ledger checks |

### Deliberate exception

Account e-mails that carry a one-time token (verify e-mail, reset password) still use the direct, best-effort `EmailSender.send`: the token must not be copied into a long-lived table. If SMTP is down at that moment the user presses "resend".

## Payload schemas

Explicit records in `OutboxPayloads`, one per type, with `schema_version`. A build refuses (dead-letters as `UNSUPPORTED_SCHEMA`) a row newer than it understands, so rolling back the application after a new version wrote events is safe: they wait for the newer build instead of being mis-read. To change a payload: add the new version, keep the old reader, bump `currentVersion`.

## Monitoring

Micrometer / Prometheus (`/actuator/prometheus`):

* `bulkmate.outbox.events{status}` - gauge per status (cached 5 s).
* `bulkmate.outbox.oldest.waiting.age.seconds` - alert when this grows.
* `bulkmate.outbox.processed{type,outcome}`, `bulkmate.outbox.handler{type,outcome}` (timer), `bulkmate.outbox.lease.recovered`.

The `outbox` health indicator reports DOWN when the worker loop has stopped ticking and degrades with a stale backlog (details are not exposed publicly).

## Not covered / limits

* Ordering is by availability time, not strict per aggregate. Handlers therefore load **current** state and are idempotent instead of relying on order.
* Exactly-once delivery to an external system is impossible; we get at-least-once plus idempotent receivers. The provider calls use the merchant reference as the idempotency key - whether a given real provider honours that is for the adapter to confirm.
