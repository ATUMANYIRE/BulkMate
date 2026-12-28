# Financial ledger and reconciliation

The ledger answers "where is every unit of money, and why?" independently of the mutable payment/order tables. It is **append-only, double-entry and enforced by the database** (migrations V9, V10). It records what the payment provider reported and what the platform decided; it does not move money.

## Principles

* **BigDecimal only**, never floating point. Each currency has `minor_units` in `currencies` (RWF = 0, USD = 2, ...). A trigger rejects an entry with more decimals than its currency allows, so "10.50 RWF" cannot exist. A test checks the table against `java.util.Currency`.
* **Balanced**: a deferred constraint trigger requires, at commit, ≥ 2 entries per journal with debits = credits. A one-sided journal cannot be committed even by hand.
* **Immutable**: `UPDATE`, `DELETE` and `TRUNCATE` on `ledger_entries` / `ledger_journals` raise an error. A mistake is fixed by posting a **compensating journal** (`LedgerService.reverse`): the mirror image, linked by `reverses_journal_id` (unique, so reversed at most once; a reversal cannot itself be reversed).
* **Idempotent**: every journal has a unique `idempotency_key` (`receipt:{txId}`, `refund:{refundId}`, `recognition:{poId}`, `settlement:{provider}:{ref}`, `reversal:{journalId}`). Re-delivering a webhook or outbox event cannot double-post.
* **Same transaction as the cause**: postings use `Propagation.MANDATORY` and commit or roll back with the payment/refund/order change.
* **Simulated money is labelled**: every journal carries `simulated`; nothing simulated is presented as real.
* **Estimated vs confirmed**: prices quoted or estimated never reach the ledger. Supplier amounts are recognised only from the *confirmed* purchase order (`unit_cost × purchased_quantity`, `shared_cost`).
* **Collected vs available**: money captured by a provider sits in `PROVIDER_CLEARING` ("collected, not yours to spend yet"). It becomes `PLATFORM_BANK` ("available") only when a settlement statement is recorded.

## Every journal carries

id, human reference (`RCPT-…`, `RFND-…`, `RECOG-…`, `STLM-…`, `REV-…`), kind, currency, group, user, payment transaction, refund, provider code and provider transaction id, `source_event` (what caused it), idempotency key, `posted_at`, correlation id (the request id). Entries: line number, account, direction D/C, amount, currency, and the same group/user/transaction for per-account queries.

## Accounts (`ledger_accounts`)

| Account | Type | Meaning |
|---|---|---|
| `PROVIDER_CLEARING` | asset | collected by a provider, not yet settled |
| `PLATFORM_BANK` | asset | settled, available |
| `CUSTOMER_FUNDS` | liability | held for participants until recognised or refunded |
| `SUPPLIER_PAYABLE` | liability | owed to suppliers for goods actually bought |
| `SHARED_COSTS_PAYABLE` | liability | delivery / logistics charges collected, owed onward (kept apart from product prices) |
| `PLATFORM_FEE_REVENUE` | revenue | platform fee on purchases that went ahead |
| `PROVIDER_FEES` | expense | fees withheld by providers, as reported on their statements |
| `PROCUREMENT_VARIANCE` | equity | goods charged to participants minus confirmed supplier cost, awaiting a policy decision |
| `RECONCILIATION_ADJUSTMENT` | equity | corrections raised while resolving discrepancies |

## Postings

| Event | Journal |
|---|---|
| Provider confirms a capture (also for captures we then reject: the money did arrive) | Dr `PROVIDER_CLEARING` / Cr `CUSTOMER_FUNDS` |
| Provider confirms a refund | Dr `CUSTOMER_FUNDS` / Cr `PROVIDER_CLEARING` |
| Supplier confirms a purchase (at distribution) | Dr `CUSTOMER_FUNDS` (the kept part) / Cr `PLATFORM_FEE_REVENUE`, Cr `SUPPLIER_PAYABLE` (confirmed goods), Cr `SHARED_COSTS_PAYABLE`, ± `PROCUREMENT_VARIANCE` |
| Settlement statement recorded (`POST /admin/settlements`, SUPER_ADMIN) | Dr `PLATFORM_BANK` net, Dr `PROVIDER_FEES` fee / Cr `PROVIDER_CLEARING` gross |
| Discrepancy resolved with a correction | mirror image of the wrong journal |

For a group that is fully distributed, `CUSTOMER_FUNDS` nets to zero: everything paid was either recognised or refunded (tested, including short supply).

Per-participant split of the kept amount across goods / shared cost / fee uses `Money.allocate` (largest remainder), so the parts add up to the cent/franc exactly.

## Reconciliation (`RECONCILIATION_RUN`, every 5 minutes, or `POST /admin/reconciliation/run`)

Opens a `reconciliation_discrepancies` row (deduplicated by `dedupe_key`; never edits history) for:

* captured payment without a receipt journal (`LEDGER_MISSING_RECEIPT`)
* completed refund without a refund journal (`LEDGER_MISSING_REFUND`)
* refund pending longer than `payments.refund_stuck_minutes` (`REFUND_STUCK`), failed refund (`REFUND_FAILED`)
* completed group without a recognition journal after the ledger cut-over (`LEDGER_MISSING_RECOGNITION`)
* recognised supplier payable ≠ confirmed purchase order (`SUPPLIER_OBLIGATION_MISMATCH`)
* any unbalanced journal (`LEDGER_IMBALANCE`; cannot occur while the triggers exist, checked in case one is dropped)
* provider says paid/failed but we disagree, amount/currency mismatch, unknown provider reference (`PROVIDER_*`, `AMOUNT_MISMATCH`, `UNMATCHED_PROVIDER_EVENT`) - from the per-intent status poll and webhooks

Stale payments additionally get one `PAYMENT_VERIFY` outbox event each (at most one per hour per intent).

Admin API (`/api/v1/admin`): `GET /ledger/balances`, `GET /ledger/journals?groupId=`, `POST /reconciliation/run`, `GET /reconciliation/discrepancies?status=`, `POST …/{id}/acknowledge` (ADMIN), `POST …/{id}/resolve` (SUPER_ADMIN; optional `reverseJournalId` posts the compensating journal), `POST/GET /settlements`.

Metric: `bulkmate.reconciliation.discrepancies{kind,severity}`. Alert on any `HIGH`.

## Upgrade from V6-V8 data

V10 backfills one receipt journal per captured payment and one refund journal per completed refund that pre-dates the ledger, using the same idempotency keys as the application, source event `BACKFILL_V10`. Rows whose currency is unknown or whose amount has too many decimals are skipped and surface as discrepancies instead of being rounded. **Purchase recognition is not backfilled** (the confirmed supplier cost was not kept in ledger form); the missing-recognition check only applies to purchase orders created after V9 was applied.

## Not covered

* No tax/VAT, invoicing, FX or multi-currency groups (a group is single-currency).
* Supplier payouts and refunds-to-participants-by-bank-transfer are not implemented; `SUPPLIER_PAYABLE` is an obligation record, not a payment.
* Provider-side statements are entered by an administrator; there is no automatic statement import.
