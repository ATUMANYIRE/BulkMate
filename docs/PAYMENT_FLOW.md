# Payment flow (commit-then-pay)

> **Status: only a SIMULATED provider is implemented.** No real payment processor, and no MTN MoMo or Airtel Money adapter, exists. No real charge can happen.
> Every intent, transaction and refund exposes `simulated: true`, and production start-up refuses to run with the simulated provider enabled.
> See `RWANDA_PAYMENTS.md` for the mobile-money design and what a real adapter needs, and "Adding a real provider" below.

Related: `OUTBOX.md` (how provider calls are made durable), `PAYMENT_RECOVERY.md` (unpaid groups, late/duplicate money), `FINANCIAL_LEDGER.md` (the books).

## Sequence

```mermaid
sequenceDiagram
  participant U as Participant
  participant API as BulkMate API
  participant G as GroupLifecycleService
  participant O as Outbox worker
  participant P as PaymentProvider
  participant DB as PostgreSQL
  U->>API: POST /groups/{id}/commitments (no payment)
  API->>DB: commitment ACTIVE (estimate only)
  Note over G: target reached -> lock
  G->>DB: freeze final price, group PAYMENT_PENDING, intent CREATED + PAYMENT_INITIATE event (one transaction, no provider call)
  O->>DB: claim PAYMENT_INITIATE (SKIP LOCKED)
  O->>P: createPayment(idempotency "pi:{commitmentId}") - no transaction open
  O->>DB: intent PENDING (+ checkout URL / provider reference)
  U->>P: pays (simulated: POST /payments/intents/{id}/simulate)
  P-->>API: POST /payments/webhooks/{provider} (signed raw body)
  API->>API: verify signature, dedupe (provider,event_id), lock group then intent
  API->>DB: transaction SUCCEEDED, intent SUCCEEDED, commitment PAID, ledger receipt journal
  API->>G: PaymentSettled -> all paid? group FUNDED -> orders created
```

For a provider that needs the payer's wallet number (`requiresPayerDetails()`, i.e. mobile money), the intent waits in `CREATED` until the participant calls
`POST /payments/intents/{id}/pay` with an MSISDN and network; only then is `PAYMENT_INITIATE` enqueued. The simulated provider does not need payer details.

## Intent state machine

Only `PaymentStateService.transition` changes `payment_intents.status`; `PaymentIntent.Status.canMoveTo` is the transition table and every move is recorded in
`payment_status_history`. (Tested: `PaymentIntentStatusTest` walks the whole table.)

`CREATED -> PENDING -> PROCESSING -> SUCCEEDED -> REFUND_PENDING -> PARTIALLY_REFUNDED / REFUNDED`; failures go to `FAILED` (the participant may start another attempt),
`EXPIRED` (window closed), `CANCELLED` (group cancelled), `REJECTED` (not accepted), `REQUIRES_REVIEW` (needs an administrator). `EXPIRED`, `CANCELLED`, `REJECTED` and
`REFUNDED` are final.

**API vocabulary change (migration V8):** the status that used to be called `REQUIRES_PAYMENT` is now `PENDING`. Existing rows were renamed by V8. `REQUIRES_PAYMENT`
remains in the Java enum only as a deprecated alias so old data would still load; it is never written. Clients that matched on the string must be updated. A partly
refunded payment now reports `PARTIALLY_REFUNDED`.

## Attempts

A participant's explicit decision starts an attempt. Attempt 1 uses merchant reference `pi:{commitmentId}`, later ones `pi:{commitmentId}:a{n}`. Each is a row in
`payment_attempts`. Nothing ever retries a charge by itself; a failed attempt stays failed until the participant starts the next one, up to `payments.max_attempts`
(default 5, then `409 TOO_MANY_PAYMENT_ATTEMPTS`). A late success for an earlier attempt is a duplicate capture and is refunded.

## Guarantees

* **No payment before lock.** `payment_intents` rows are created only by `GroupLifecycleService.lock`. There is no API to create one.
* **No provider call inside a database transaction.** Locking a group writes the intent and the outbox event atomically; the provider is called afterwards by a worker, so a slow or dead provider cannot hold the group lock or exhaust the connection pool, and a crash cannot lose the request (`OUTBOX.md`).
* **Idempotent creation.** Provider idempotency key `pi:{commitmentId}` (`:a{n}`); `payment_intents.commitment_id` is `UNIQUE`; the outbox event is de-duplicated on `pay.init:{intent}:{attempt}`.
* **Webhook authenticity.** HMAC-SHA256 over the *raw* body, constant-time compare; bad signature -> `400 INVALID_WEBHOOK`, no state change.
* **Webhook idempotency.** `payment_webhook_events (provider_code, event_id)` is unique; the insert happens in the same transaction as the effect. Eight concurrent deliveries of one event capture once (`GroupConcurrencyIT`).
* **Webhook matching.** An event is matched to an intent by provider reference, then by any `payment_attempts` row (provider reference or merchant reference), so a late callback for an old attempt is still recognised.
* **Amount check.** A success event whose amount/currency/merchant reference differs from the intent raises a `HIGH` fraud flag, is **not** marked paid, and is refunded.
* **Late/duplicate money is never kept.** Success after expiry (`LATE_PAYMENT`) or a second payment for a paid intent (`DUPLICATE_PAYMENT`) is recorded as a `REJECTED` transaction, receipted in the ledger and refunded.
* **Refunds are asynchronous and capped.** Refund rows are created in the business transaction, the provider is asked by `REFUND_INITIATE` (retry with backoff, dead letter, admin replay). A database trigger refuses live refunds that add up to more than was captured; refunds are idempotent per `(intent, reason key)`. A refund the provider refuses outright ends `FAILED`, opens a HIGH `REFUND_FAILED` discrepancy, and can be retried with `POST /api/v1/admin/refunds/{id}/retry`.
* **Reconciliation.** `PAYMENT_VERIFY` polls the provider for intents still unpaid after `payments.reconcile_after_minutes` (default 15) and applies a paid status through the same code path as a webhook. An unreachable provider is retried, never read as "unpaid". Separately, `RECONCILIATION_RUN` (every 5 minutes) checks the ledger against payments and refunds (`FINANCIAL_LEDGER.md`).
* **Ledger.** Every capture (including rejected ones) and every confirmed refund posts a balanced, immutable double-entry journal in the same transaction.

## Simulated provider
`SimulatedPaymentProvider` keeps a ledger in table `simulated_ledger`, signs events with `SIMULATED_WEBHOOK_SECRET` and exposes
`POST /api/v1/payments/intents/{id}/simulate` with outcomes `SUCCESS`, `FAILURE`, `SUCCESS_WITHOUT_WEBHOOK` (to exercise reconciliation). Enabled only when
`bulkmate.payments.simulated-enabled=true` (profiles `dev`, `test`). Tests also use a test-only mobile-money-shaped subclass (`MobileMoneyFlowIT`) to exercise the
payer-details, attempts and late-callback paths; it is not part of the main code.

## Known limitations
* Supplier **payout/disbursement** is not implemented (`PaymentDisbursementProvider` is an interface only). Supplier amounts are recognised in the ledger as payable; settlement statements are entered by a SUPER_ADMIN.
* Currency conversion is not implemented: a group has one currency, and a commitment is paid in it.
* Provider statements are not imported automatically; settlements are recorded by hand (`POST /admin/settlements`).
* There is no top-up payment: a group cannot be re-priced upwards (`PAYMENT_RECOVERY.md`).

## Adding a real provider
1. Implement `PaymentProvider` (`createPayment`, `fetchStatus`, `parseWebhook`) **and** `RefundProvider` (`refund`), and register it as a `@Component` with `code()` e.g. `MTN_MOMO`. For mobile money also implement `requiresPayerDetails() = true`.
2. Put its secrets in environment variables (never in git), configure `bulkmate.payments.providers.<CODE>` (the production guard then checks https URLs and credentials) and set `bulkmate.payments.default-provider`.
3. Map the processor's events to `ProviderEvent` (`PAYMENT_SUCCEEDED`, `PAYMENT_FAILED`, `REFUND_SUCCEEDED`); everything else is already provider-agnostic. Classify errors with `PaymentProviderException` (retryable vs permanent).
4. Use the processor's sandbox first; add contract tests against its test mode (`RWANDA_PAYMENTS.md` lists what must be verified).
