# API

Base path `/api/v1`. Interactive reference: **Swagger UI `http://localhost:8080/swagger-ui.html`**, machine-readable spec `http://localhost:8080/v3/api-docs` (both disabled by `SWAGGER_ENABLED=false`, which is the prod default).
This page is the human-readable inventory; Swagger is generated from the code and is authoritative for request/response schemas.

## Conventions
* **Auth**: `Authorization: Bearer <access JWT>` (15 min). Refresh with `POST /auth/refresh` — refresh tokens are single-use and rotated; replaying an old one revokes the whole token family.
* **Access levels** in the tables: `public` (no token) · `user` (any signed-in, active user) · `organizer`/`supplier`/`owner` (object-level rule enforced in the service: other people's private objects — commitments, orders, payments, draft groups — answer 404 so ids are not probeable; acting on a visible group you do not manage answers 403) · `admin` (ADMIN or SUPER_ADMIN) · `super` (SUPER_ADMIN only).
* **Errors**: one shape everywhere — `{"timestamp","status","code","message","path","requestId","violations":[{"field","message"}]?,"details"?}` (the last two only when present). `code` is a stable machine string (`VALIDATION_FAILED`, `NOT_FOUND`, `GROUP_NOT_OPEN`, `IDEMPOTENCY_IN_PROGRESS`, …). Stack traces and SQL are never returned.
* **Pagination**: `?page=0&size=20&sort=field,desc` → `{"items":[…],"page","size","totalElements","totalPages"}`. `size` is capped at 100 and sort fields are whitelisted per endpoint.
* **Idempotency**: `POST /groups/{id}/commitments` (join) and `PATCH /commitments/{id}` accept `Idempotency-Key` (8–100 chars of `A-Za-z0-9_.:-`). Same key + same body replays the stored first response; same key + different body → `422 IDEMPOTENCY_KEY_REUSED`; a duplicate that arrives while the first is still running waits for it and then replays (a stuck one → `409 IDEMPOTENCY_IN_PROGRESS`). The marker commits atomically with the business change, so a failed request can be retried with the same key. Payment-side idempotency (provider calls, refunds, webhooks) is internal and keyed by intent/event ids, not a header.
* **Money** is a JSON string/number with decimal places (`"20.00"`), never a float computation; every amount carries an ISO-4217 `currency`.
* **Rate limits** (per minute; per user when signed in, per client IP for anonymous, auth and webhook traffic; Redis-backed, `429` + `Retry-After`): auth 20, general API 300, product submit/extract 10, webhooks 600. Body limit 1 MiB → `413`.
* **Request id**: every response carries `X-Request-Id` (echoed from the request if it is 8–64 chars of `A-Za-z0-9-`, otherwise a generated UUID).

## Auth — `/auth`
| Method & path | Access | Purpose |
|---|---|---|
| `POST /auth/register` | public | Create account (password 10–72 chars, upper/lower/digit); sends verification e-mail |
| `POST /auth/login` | public | Access + refresh token; failed attempts are throttled and the account is temporarily locked |
| `POST /auth/refresh` | public | Rotate refresh token |
| `POST /auth/logout` | user | Revoke the presented refresh token |
| `POST /auth/logout-all` | user | Revoke every session (also invalidates access tokens issued before now) |
| `POST /auth/password/forgot` | public | Always 202 (no account enumeration) |
| `POST /auth/password/reset` | public | One-time token; revokes all sessions |
| `POST /auth/password/change` | user | Needs current password; revokes other sessions |
| `POST /auth/verify-email`, `POST /auth/verify-email/resend` | public / user | E-mail verification |

## Profile — `/users/me`
`GET`, `PATCH /users/me` · `GET/POST /users/me/addresses`, `PUT/DELETE /users/me/addresses/{id}` · `GET/PUT /users/me/preferences` (notification channels). All `user`, own data only.

## Catalog & product matching
| Method & path | Access | Purpose |
|---|---|---|
| `GET /products`, `/products/{id}`, `/products/{id}/variants`, `/products/{id}/listings` | public | Browse canonical products, variants, retailer listings |
| `GET /categories`, `GET /ecommerce/providers` | public | Category tree; provider capability/status list |
| `POST /products/extract` | user | Dry-run: fetch and parse a product URL (SSRF-guarded, robots-aware), nothing saved |
| `POST /products/submit` | user | Extract + save listing, then run matching |
| `GET /products/variants/{variantId}/matches` | user | Cross-store match suggestions with confidence + reasons |
| `POST /products/matches/{id}/confirm`, `/reject` | owner/admin | Resolve a low-confidence suggestion |

## Groups — `/groups`
| Method & path | Access | Purpose |
|---|---|---|
| `POST /groups` | organizer (verified user; role granted on first create) | Create DRAFT with price tiers, target/min/max quantity, deadline, fulfilment type |
| `GET /groups` | public | Search/filter (status, category, product, price, deadline, text); anonymous sees only non-DRAFT |
| `GET /groups/{id}` · `/progress` · `/price-tiers` | public (DRAFT: organizer/admin) | Detail, progress to next tier, tier table |
| `GET /groups/{id}/participants` | organizer/admin | Live participants: user id, display name, quantity, status |
| `PATCH /groups/{id}` | organizer | Edit while DRAFT (restricted once open) |
| `POST /groups/{id}/publish` | organizer | DRAFT → OPEN |
| `POST /groups/{id}/lock` | organizer/admin | Lock early once the minimum is met; creates payment intents (409 `CANNOT_LOCK_YET` while the minimum, a required supplier quote or a payment provider is missing) |
| `POST /groups/{id}/cancel` | organizer/admin | Cancel; refunds anything already paid (organizer cannot cancel after PAYMENT_PENDING) |
| `POST /groups/{id}/commitments` | user | Join (quantity, fulfilment, address); `Idempotency-Key` supported |
| `POST /groups/{id}/quotes`, `GET /groups/{id}/quotes` | supplier / organizer+admin | Submit / list supplier quotes (tiered unit prices, MOQ, lead time, validity) |
| `POST /groups/{id}/quotes/{quoteId}/accept` | organizer/admin | Accept a quote → final tiers come from it |

## Commitments — `/commitments`
`GET /commitments` (mine) · `GET /commitments/{id}` · `PATCH /commitments/{id}` (change quantity/address while the group accepts commitments; `Idempotency-Key` supported) · `DELETE /commitments/{id}` (withdraw; allowed only before lock). Owner only.

## Payments — `/payments`
| Method & path | Access | Purpose |
|---|---|---|
| `GET /payments/intents`, `/intents/{id}`, `/intents/{id}/transactions`, `/intents/{id}/refunds` | owner/admin | The caller's intents with attempts and refunds |
| `POST /payments/intents/{id}/simulate` | owner | **Dev/test only** (404 unless `bulkmate.payments.simulated-enabled`): `{outcome: SUCCESS\|FAILURE\|SUCCESS_WITHOUT_WEBHOOK}`. Moves no real money |
| `POST /payments/webhooks/{provider}` | public, **signature-verified** | Provider callbacks; HMAC check, de-duplicated on `(provider,event_id)`, amount/currency cross-checked |

## Suppliers, quotes, purchase orders
| Method & path | Access | Purpose |
|---|---|---|
| `POST /suppliers/register` | user | Apply as supplier (status PENDING until an admin approves) |
| `GET/PUT /suppliers/me` | supplier | Own profile |
| `GET/POST /suppliers/me/listings`, `DELETE /suppliers/me/listings/{id}` | supplier | Which variants they can supply, with reference price/MOQ |
| `GET /suppliers/me/quotes`, `POST /suppliers/me/quotes/{id}/withdraw` | supplier | Own quotes |
| `GET /suppliers/me/purchase-orders` | supplier | POs addressed to them |
| `GET /suppliers/{id}` | user | Public supplier profile + rating |
| `GET /suppliers/{id}/reviews` | public to signed-in users | Reviews of a supplier |
| `GET /purchase-orders/{id}` | supplier/organizer/admin | PO detail |
| `POST /purchase-orders/{id}/confirm`, `/reject` | supplier (own PO) or admin | Report the real purchase outcome: confirmed quantity/price/tracking, or failure → group refunds |

## Orders & fulfilment
| Method & path | Access | Purpose |
|---|---|---|
| `GET /orders`, `GET /orders/{id}` | owner / group staff | Own orders; staff = organizer, assigned supplier, admin |
| `GET /groups/{groupId}/orders` | staff | All orders of a group |
| `POST /orders/{id}/ship` | staff | Carrier, tracking number → SHIPPED |
| `POST /orders/{id}/ready-for-pickup` | staff | Pickup-type orders |
| `POST /orders/{id}/deliver` | staff | → DELIVERED (may complete the group) |
| `POST /orders/{id}/confirm-receipt` | owner | Customer confirms receipt |
| `POST /orders/{id}/exceptions` | owner/staff | Report damage/missing/wrong item |
| `POST /orders/{id}/disputes` | owner | Open a dispute (admin resolves) |
| `POST /orders/{orderId}/review` | owner | One review per delivered order; updates supplier rating |

## Notifications — `/notifications`
`GET /notifications` (feed, `?unread=true`), `GET /notifications/unread-count`, `POST /notifications/{id}/read`, `POST /notifications/read-all`. Own data only.
**WebSocket (STOMP) `/ws`**: send `Authorization: Bearer <jwt>` in the STOMP `CONNECT` headers. Subscribe to `/user/queue/notifications` (private) or `/topic/groups/{groupId}` (non-draft group progress/status). Client SEND is rejected.

## Admin — `/admin/**` (admin; `super` where noted)
| Path | Purpose |
|---|---|
| `GET /admin/users`; `POST /admin/users/{id}/suspend`, `/activate`; `PUT /admin/users/{id}/roles` | User management. Granting/removing ADMIN or SUPER_ADMIN, or touching a super admin, needs **super** |
| `GET /admin/groups`; `POST /admin/groups/{id}/cancel` | Cross-group view; force-cancel with refunds |
| `POST/GET /admin/groups/{id}/purchase-orders` | Create a **manual** PO for a FUNDED group (when no quote was accepted) / list POs |
| `POST /admin/sweep` | Run deadline + payment-deadline processing now (same code the scheduler runs) |
| `GET /admin/suppliers`; `POST /admin/suppliers/{id}/approve`, `/suspend`; `PUT /admin/suppliers/{id}/integration-mode` | Supplier approval; `API` mode is rejected with 501 (no real supplier APIs implemented) |
| `GET /admin/payments/intents`; `GET /admin/refunds`; `POST /admin/refunds/{id}/retry`; `POST /admin/payments/reconcile` | Payment operations and manual reconciliation |
| `GET /admin/fraud-flags`; `POST /admin/fraud-flags/{id}/resolve` | Fraud review queue |
| `GET /admin/disputes`; `POST /admin/disputes/{id}/resolve` · `GET /admin/exceptions`; `POST /admin/exceptions/{id}/resolve` | Dispute / exception handling (resolution can trigger a refund) |
| `POST/PUT/DELETE /admin/categories` | Category management |
| `PUT /admin/ecommerce/providers/{code}` | Enable/disable a retailer integration |
| `GET /admin/settings`; `PUT /admin/settings/{key}` (**super**) | Platform settings (fee, rules, windows) |
| `GET /admin/audit-logs` | Filterable audit trail (who did what, to which entity) |
| `GET /admin/analytics/overview` · `/groups` · `/categories` · `/suppliers` | Aggregates: GMV, fees, success rate, funnel, savings, supplier performance |

### Added by BHM-1
| Endpoint | Purpose |
|---|---|
| `POST /payments/intents/{id}/pay` `{msisdn, network}` | the participant's explicit decision to pay (or to try again after a failed attempt); required for mobile-money style providers; queues the provider request through the outbox |
| `GET /commitments/{id}/repricing`; `POST …/accept`, `…/decline` | consent to a re-priced amount (policy `SHRINK_IF_REPRICED`) |
| `GET /delivery-zones?country=` | public reference data (active zones; default country from configuration); `GET/POST /admin/delivery-zones`, `PUT /admin/delivery-zones/{id}` |
| `POST /auth/mfa/enroll`, `POST /auth/mfa/confirm`, `GET /auth/mfa`; `DELETE /admin/users/{id}/mfa` (**super**) | TOTP enrolment, status, and reset of a lost device |
| `GET /admin/outbox`, `/admin/outbox/stats`; `POST /admin/outbox/{id}/replay`, `/admin/outbox/replay-dead-letters` | outbox inspection and dead-letter replay (no payloads are returned) |
| `GET /admin/ledger/balances`, `/admin/ledger/journals`; `POST /admin/reconciliation/run`; `GET /admin/reconciliation/discrepancies`; `POST …/{id}/acknowledge`, `…/{id}/resolve` (**super**) | ledger and reconciliation |
| `POST/GET /admin/settlements` (**super** to record) | settlement statements: collected money becomes available only when one is recorded |

Payment intent statuses in responses: `CREATED`, `PENDING` (was `REQUIRES_PAYMENT`), `PROCESSING`, `SUCCEEDED`, `FAILED`, `EXPIRED`, `REJECTED`, `CANCELLED`, `REFUND_PENDING`, `PARTIALLY_REFUNDED`, `REFUNDED`, `REQUIRES_REVIEW`.

## Dev only
`GET /dev/emails` — returns the in-memory outbox (verification and reset links). Exists only when `bulkmate.dev.enabled=true`; the app refuses to start in `prod` with it on.

## Operational
`GET /actuator/health[/liveness|/readiness]` and `/actuator/info` are public; every other actuator endpoint requires admin.
