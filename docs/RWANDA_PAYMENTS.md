# Rwanda payments (MTN MoMo, Airtel Money)

Rwanda is the launch market. This document says what the code does for it, what it deliberately does **not** do, and what I could and could not verify.
**No real Mobile Money call has ever been made from this code base. No real charge has been initiated. Nothing here is "payment-ready for production".**

## 1. What is verified, what needs credentials, what is unavailable

| Item | Status | Basis |
|---|---|---|
| MTN MoMo and Airtel Money exist as the two Mobile Money networks in the market config | Configured | `bulkmate.market.payment-networks` |
| MTN MoMo "Collection / request to pay" as an asynchronous push-to-pay with a status endpoint | **Reported by third-party tutorials only; not verified against the official portal** | The official documentation sites (`momodeveloper.mtn.com`, `developers.airtel.africa`) are single-page apps behind sign-in; a plain fetch returned navigation text only, so no endpoint, header or field name could be confirmed first-hand |
| Whether MTN or Airtel **sign** their callbacks | **Unknown / not verified** | Third-party sources disagree or are silent; one says MTN callbacks are unsigned. Official documents were not reachable |
| Rwanda being enabled on a given sandbox/production application | **Needs credentials** | Depends on the merchant's onboarding with each provider |
| Exact request/response fields, token lifetimes, error codes, rate limits, refund/disbursement APIs | **Unavailable to me** | Requires the providers' authenticated portals |
| Fees, settlement timelines, limits | **Unavailable** | Contract-specific. The code never assumes any (see §6) |

Because of that, **no MTN or Airtel HTTP adapter was written.** Writing one from third-party blog posts would mean inventing endpoints, headers and field names, and I was told not to. What exists is everything *around* the adapter, so that a verified adapter is a bounded piece of work:

* the provider SPI (§2),
* the payment state machine, callback handling, polling recovery, refunds and ledger (see `PAYMENT_FLOW.md`, `PAYMENT_RECOVERY.md`, `FINANCIAL_LEDGER.md`),
* MSISDN handling (§3),
* configuration slots and production start-up guards (§4).

## 2. Provider-independent interfaces (`com.bulkmate.payments`)

| Interface | Purpose |
|---|---|
| `PaymentCollectionProvider` | Start collecting from a payer (`CollectionRequest`: merchant reference, amount, currency, `Payer` MSISDN + network). Must be idempotent on the merchant reference |
| `PaymentStatusProvider` | Ask the provider for the terminal state of a reference (PAID / FAILED / PROCESSING / UNKNOWN). Used for recovery when a callback never arrives |
| `PaymentWebhookVerifier` | Authenticate a callback from its raw bytes and headers **before** it is parsed |
| `RefundProvider` | Return money, idempotent on our refund key |
| `PaymentDisbursementProvider` | Pay out (interface only; nothing implements or calls it) |
| `MobileMoneyProvider` | Marker for providers that need the payer's number and network (`requiresPayerDetails()`) |
| `PaymentProvider` | Aggregate of the above, registered in `PaymentProviders` |

`PaymentProviderException(retryable, code)` separates "try again" (timeout, 5xx, rate limit, DNS) from "stop" (rejected by the provider). The outbox turns the first into retries with backoff and the second into a failed attempt.

The `SIMULATED` provider implements all of it for development and tests. It is **refused in `prod`** by `StartupGuards` (unchanged) and every ledger row it produces carries `simulated = true`.

## 3. MSISDN normalisation (`com.bulkmate.market.MsisdnNormalizer`)

* Input such as `0788 123 456`, `+250 788 123 456`, `250788123456` or `00250788123456` becomes E.164 `+250788123456`.
* The rules (calling code `250`, 9 national digits, mobile numbers start with `7`) come from `bulkmate.market.*`, not from code.
* Anything else is rejected with a validation error; letters, wrong length, landlines and other countries' numbers never reach a provider.
* **A prefix does not prove the network.** Numbers are portable, so `network-prefix-hints` is an *optional hint* (empty by default - I did not verify any prefix-to-operator table) and the participant states the network explicitly in `POST /api/v1/payments/intents/{id}/pay` (`{"msisdn": "...", "network": "MTN_MOMO"}`). The network must be one of `bulkmate.market.payment-networks`.
* The full MSISDN is stored on the payment intent only (needed to retry), never in the outbox, logs or audit details, and is returned to the owner masked (`+2507••••••56`).

## 4. Configuration

```yaml
bulkmate:
  market:
    country: RW
    currency: RWF
    timezone: Africa/Kigali
    calling-code: "250"
    national-number-length: 9
    mobile-leading-digits: ["7"]
    payment-networks: [MTN_MOMO, AIRTEL_MONEY]
    network-prefix-hints: {}            # optional; unverified, so empty
  payments:
    default-provider: SIMULATED         # prod must not be SIMULATED
    request-timeout: 10s
    provider-retry-limit: 3
    webhook-base-url: https://api.example.com   # the public base URL providers call back to
    providers:
      MTN_MOMO:
        enabled: false
        environment: sandbox            # sandbox | production
        base-url: ""                    # supplied by the provider's portal; not assumed here
        callback-url: ""
        credentials: {}                 # opaque map filled from environment variables; field names are the adapter's, not invented here
      AIRTEL_MONEY:
        enabled: false
        environment: sandbox
        base-url: ""
        callback-url: ""
        credentials: {}
```

Country, currency and timezone are read from this block; no domain code hardcodes `RW`, `RWF` or `Africa/Kigali`. `RWF` has zero minor units (`currencies` table, `Money`), so amounts are whole francs and are never rounded to fractions.

`ProviderSettings.toString()` redacts the credentials map, and credentials are never returned by any API or logged. Production start-up refuses: the simulated provider, an enabled provider with an empty `base-url`/`callback-url`/credentials, a `sandbox` environment, and a non-HTTPS callback URL.

## 5. Rules the payment pipeline enforces for any mobile-money provider

* A payment is confirmed **only** by a terminal provider result that passed callback authentication or a status poll, and whose merchant reference, amount and currency match our records. A client-side redirect or a "pending" push never confirms anything.
* Callback authentication happens on the raw bytes **before** parsing. A provider whose callbacks are not signed (see §1) must not be trusted on callback content alone: the adapter must treat the callback as a *hint* and confirm with `PaymentStatusProvider.fetchStatus` (the code path exists: `PaymentReconciliationService.verifyIntent`).
* Duplicate, out-of-order and late callbacks are idempotent (see `PAYMENT_FLOW.md`).
* A failed attempt of a single-use provider moves the intent to `FAILED`; the participant starts attempt *n+1* explicitly (`/pay`), with a fresh merchant reference `…:a{n}`, up to `payments.max_attempts`. There is never an automatic second charge.
* Refunds are asynchronous, idempotent and capped at the captured amount (DB trigger).

## 6. Money rules that are *not* assumed

* No provider fee schedule, settlement delay or transaction limit is hardcoded. Provider fees enter the ledger only from an administrator-recorded **settlement statement** (`POST /api/v1/admin/settlements`) and are shown separately from revenue.
* Delivery charges are separate from product prices (`shared_cost` on the quote / group) and posted to their own payable account.
* `delivery_zones` (V11) is configurable reference data per country (code, name, currency, fee, active) with admin CRUD and a public read. It is **not yet wired into group pricing**: no local fee is invented or applied.

## 7. What a real go-live would still need (not done)

1. Onboarding with each provider and the sandbox credentials.
2. An adapter per provider written from the provider's authenticated documentation, behind the SPI above, with contract tests against the provider's sandbox.
3. Confirmation of each provider's callback authentication; if none exists, status-poll confirmation only.
4. Confirmation of refund and reversal capabilities per provider; every adapter must implement `RefundProvider`; if a provider's API cannot refund, its adapter must throw a permanent error, which leaves the refund `FAILED`, opens a HIGH `REFUND_FAILED` discrepancy and keeps it visible for manual handling and admin retry (`POST /api/v1/admin/refunds/{id}/retry`) instead of pretending it succeeded.
5. Legal/regulatory review (licensing, KYC, data protection) - out of scope for this code base and not claimed.
