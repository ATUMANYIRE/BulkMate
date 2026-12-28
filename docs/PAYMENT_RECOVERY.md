# Group payment recovery

What happens when a group is locked, participants have been asked to pay, and the payment window closes with some of them unpaid.

## Rules that always hold

* No supplier purchase happens before the group is `FUNDED`; `FUNDED` requires nobody to be still `PAYMENT_PENDING` and at least one to be `PAID`.
* A participant's agreed amount is never changed silently. Changing it needs their explicit acceptance, and nobody is ever asked to pay *more*.
* There is never a second charge without an explicit participant action (`POST /payments/intents/{id}/pay` starts attempt n+1; nothing retries a charge by itself).
* Refunds are asynchronous outbox events: idempotent (unique key per refund, DB cap at the captured amount), they survive restarts and provider outages and are retried with backoff.
* Everyone affected is notified (in-app + e-mail via the outbox).
* Only `GroupLifecycleService` changes a group's status. Locking order is unchanged: group row, then children.

## Configuration (`bulkmate.payments.recovery.*`)

| Key | Default | Meaning |
|---|---|---|
| `policy` | `ALL_OR_REFUND` | `ALL_OR_REFUND`, `WAIT_AND_RETRY` or `SHRINK_IF_REPRICED`. An unknown value means `ALL_OR_REFUND` |
| `grace-period` | `0s` | time after the payment deadline during which an in-flight payment is still accepted (and the policy is not yet applied). New payments cannot be *started* after the deadline |
| `extension` / `max-extensions` | `6h` / `2` | WAIT_AND_RETRY: length and hard bound |
| `consent-window` | `24h` | SHRINK_IF_REPRICED: time participants have to answer |

## Policies

### `ALL_OR_REFUND` (default)
At deadline + grace the group becomes `FAILED` (`PAYMENT_DEADLINE_MISSED`); unpaid commitments are cancelled, paid ones refunded in full. Same behaviour as before BHM-1 when the grace period is 0.

### `WAIT_AND_RETRY`
Up to `max-extensions` times: the group's payment deadline and every outstanding intent's expiry move out by `extension`; each unpaid participant gets a "more time to pay" notification. The group stays `PAYMENT_PENDING`; when the last one pays it becomes `FUNDED`. When the extensions are used up it falls back to `ALL_OR_REFUND`. The sweep is idempotent: re-running it before the new deadline changes nothing.

### `SHRINK_IF_REPRICED` - partially implemented
The group may go ahead without the participants who did not pay. The remaining participants are re-priced on the remaining quantity (tier price, shared-cost split, fee):

* **no amount changes** (e.g. same tier, no shared cost): the group shrinks immediately - unpaid commitments are cancelled and the participants told ("you have not been charged"), the paid ones keep exactly what they agreed, orders are created for them only, status `FUNDED`.
* **some amounts would be *lower***: each affected participant gets a proposal (`GET /commitments/{id}/repricing`); `POST …/accept` or `…/decline`. The group is held in `PAYMENT_PENDING` with `recovery_state = AWAITING_CONSENT`. All accept ⇒ the amounts are applied, the difference refunded (`REPRICE_DIFFERENCE`) and the group funded. Any decline or the window expiring ⇒ `FAILED`, everyone refunded. Unpaid intents are expired as soon as the proposal opens, so a late payment is refunded rather than silently joining a re-priced group.
* **any amount would be *higher*** (the usual outcome: fewer buyers means a worse tier and a bigger share of shared costs): **not supported** - that would need a top-up charge. The group falls back to `ALL_OR_REFUND`.
* fewer remaining participants than `min_participants`, or less than the accepted quote's minimum order quantity: fall back to `ALL_OR_REFUND`.

*Not implemented:* top-up payments after a price rise (needs more than one payment intent per commitment). Because tiers reward volume, a decrease cannot arise from the normal pricing rules; the consent path is exercised in tests by changing the stored agreed amount directly.

## Late and duplicate money

* A payment confirmed after the group failed/was shrunk/expired is recorded, receipted in the ledger and refunded (`LATE_PAYMENT`).
* A second capture for an already-paid intent is refunded (`DUPLICATE_PAYMENT`). An identical callback event is deduplicated by provider event id and does nothing.
* Wrong amount / currency / merchant reference: the capture is rejected, refunded, and a fraud flag is raised.
* Missing callbacks: `PAYMENT_VERIFY` polls the provider for stale intents; an unreachable provider is retried, never read as "unpaid".

## Failure behaviour

| Situation | Behaviour |
|---|---|
| Provider down when the refund is due | refund stays `PENDING`, `REFUND_INITIATE` retries with backoff, then dead-letters for an administrator (`/admin/outbox`); reconciliation flags `REFUND_STUCK` |
| Application restarts mid-recovery | state is in PostgreSQL (group, intents, refunds, outbox); sweeps and workers pick it up |
| Two instances sweep at once | the group row lock serialises them; the second sees the new state and does nothing |
