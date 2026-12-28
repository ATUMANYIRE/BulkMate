# Group lifecycle

`GroupStatus` is the single source of truth (`GroupStatus.canMoveTo`). `GroupLifecycleService` is the only code that changes it, always under the group
row lock. Any other transition is rejected with `409 INVALID_GROUP_TRANSITION`.

```mermaid
stateDiagram-v2
  [*] --> DRAFT: POST /groups (publish=false)
  [*] --> OPEN: POST /groups (publish=true)
  DRAFT --> OPEN: publish
  DRAFT --> CANCELLED
  OPEN --> TARGET_REACHED: committed >= target AND participants >= min
  TARGET_REACHED --> OPEN: someone withdraws / lowers quantity
  OPEN --> FAILED: deadline passed, target not reached
  OPEN --> CANCELLED: organizer / admin
  TARGET_REACHED --> LOCKED: lock policy ON_TARGET, or AT_DEADLINE at deadline, or organizer "lock now"
  TARGET_REACHED --> FAILED: deadline + supplier quote required but none accepted
  LOCKED --> PAYMENT_PENDING: final prices computed, payment intents created (same transaction)
  PAYMENT_PENDING --> FUNDED: every intent SUCCEEDED
  PAYMENT_PENDING --> FAILED: payment deadline (+ grace) passed, policy ALL_OR_REFUND (paid ones refunded)
  PAYMENT_PENDING --> PAYMENT_PENDING: WAIT_AND_RETRY extends the deadline / SHRINK_IF_REPRICED awaits consent
  PAYMENT_PENDING --> FUNDED: SHRINK_IF_REPRICED, paid participants only (no amount changes, or all accept)
  FUNDED --> PURCHASING: purchase order submitted (accepted quote, or admin-created PO)
  PURCHASING --> PURCHASED: supplier confirms (full or short)
  PURCHASING --> FAILED: supplier cannot fulfil -> everyone refunded
  PURCHASED --> DISTRIBUTING: orders allocated from what was actually purchased
  DISTRIBUTING --> COMPLETED: every order DELIVERED / REFUNDED / CANCELLED
  FUNDED --> CANCELLED: admin (refunds)
  PURCHASING --> CANCELLED: admin (refunds)
```

`LOCKED` and `PURCHASED` are passed through inside one transaction (they are recorded in the audit log and events but are not observable as a resting
state through the API). A group that is `FUNDED` without an accepted quote *rests* there until an administrator creates a purchase order
(`POST /api/v1/admin/groups/{id}/purchase-orders`).

## Rules

| Topic | Rule |
|---|---|
| Target | `committedQuantity >= targetQuantity` **and** `participantCount >= minParticipants` |
| Lock policy | `ON_TARGET` locks the moment the target is reached; `AT_DEADLINE` waits for the deadline (the organizer may lock early) |
| Supplier-quote gate | If platform setting `pricing.require_supplier_quote=true`, a group cannot lock until the organizer accepted a supplier quote; at the deadline it fails with `NO_SUPPLIER_QUOTE` |
| Payment provider gate | A group will not lock if no payment provider is available (prod without a real provider), so nobody is asked to pay through a provider that does not exist |
| Joining | only `OPEN`/`TARGET_REACHED`, before the deadline, within `maxQuantity` and `maxQuantityPerUser`; one live commitment per user |
| Withdrawal | allowed until the group locks; afterwards `409 COMMITMENT_LOCKED` |
| Payment window | `paymentWindowHours` (default 48, platform setting) from the lock; missing it fails the whole group (see below) |
| Deadline | at most `groups.max_duration_days` (default 90); it may only be extended |

### Why a missed payment fails the group (default policy)
Tier prices and shared costs were frozen for the *full* committed quantity. If only some participants pay, the price others were promised no longer holds.
The default (`ALL_OR_REFUND`) is therefore `FAILED (PAYMENT_DEADLINE_MISSED)`: unpaid commitments are cancelled, intents expire, **everyone who paid is refunded**
(asynchronously, through the outbox).

`bulkmate.payments.recovery.policy` can instead pick `WAIT_AND_RETRY` (bounded deadline extensions) or `SHRINK_IF_REPRICED` (go ahead with the people who paid, only if
no one would pay more; participants must consent to any change). A grace period lets payments already in flight land before the policy applies. Details, limits and
what is *not* implemented (top-up payments) are in `PAYMENT_RECOVERY.md`.

## Commitment states
`ACTIVE` (before lock; non-binding estimate) → `LOCKED` (final price frozen) → `PAYMENT_PENDING` → `PAID` → `FULFILLED`.
Side exits: `CANCELLED` (withdrawn, or group failed/cancelled before payment), `REFUNDED` (paid, then refunded in full).
A partial refund (short supply) leaves the commitment `PAID`/`FULFILLED`.

## Failure paths (all covered by `GroupFlowIT`, `GroupRulesIT`)

| Situation | Outcome |
|---|---|
| Target never reached | deadline sweep → `FAILED (TARGET_NOT_REACHED)`, commitments `CANCELLED`, **no payment was ever requested** |
| Group expires under `AT_DEADLINE` with target met | locks at the deadline |
| Participant withdraws before lock | commitment `CANCELLED`, counts recomputed, group may fall back `TARGET_REACHED → OPEN` |
| Payment attempt fails | intent becomes `FAILED`, `failureCount++`; the participant may start another attempt (`/pay`, up to `payments.max_attempts`) until the window closes; nothing retries a charge automatically |
| Only some pay | payment-deadline sweep applies the recovery policy; default `FAILED (PAYMENT_DEADLINE_MISSED)`, paid refunded, unpaid expired |
| Payment arrives after expiry, or for an earlier attempt | recorded as a `REJECTED` capture, receipted in the ledger, then **automatically refunded** (`LATE_PAYMENT` / `DUPLICATE_PAYMENT`) |
| Payment provider down at lock time | the lock does not call it: intents are stored `CREATED` with a `PAYMENT_INITIATE` outbox event, retried with backoff; the group is not held up |
| Duplicate webhook | second delivery is a no-op (`DUPLICATE`) |
| Supplier purchase fails | `FAILED (SUPPLIER_PURCHASE_FAILED)`, everyone refunded, supplier reliability drops. A supplier that is merely *unreachable* is retried by the outbox and does not fail the group |
| Supplier delivers fewer units | proportional (largest-remainder) allocation, pro-rata partial refunds, `SHORT_SUPPLY` exception per affected order |
| Allocation would exceed purchased quantity | refused by the service **and** by a database trigger (`enforce_allocation_cap`) |
| Order lost / damaged / disputed | exception or dispute → admin resolves with or without refund |

## Distribution on short supply
Given orders `q₁…qₙ` and `P < Σqᵢ` purchased units, order *i* receives `⌊qᵢ·P/Σq⌋` plus one extra unit for the largest fractional remainders (ties: earliest
order) — so the shares sum to exactly `P` and nobody gets more than they ordered. The refund for order *i* is `amountPaid − round(amountPaid · shareᵢ / qᵢ)`.

## Concurrency and counters
Every writer takes the group row lock first (`BuyingGroupRepository.lockById`), then children, so joins, quantity changes, withdrawals, payments, sweeps and webhooks serialise
per group. `GroupConcurrencyIT` races these against each other (quantity changes vs withdrawals, joins vs cancel, four parallel deadline sweeps, the last payment vs the payment
deadline, eight identical webhooks, parallel refunds) and checks the invariants afterwards: counters match live commitments, nothing is over-committed, one payment request per
participant, every payment captured once, refunds never above what was captured.

A group that ends `FAILED` or `CANCELLED` keeps its last `committed_quantity` / `participant_count` as a record of how far it got; only live groups' counters are compared with their
live commitments.
