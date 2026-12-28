# Security

This document describes what is implemented and tested, and — just as important — what is not. The BHM-1 hardening pass (what was reviewed, found, fixed and left open) is in `SECURITY_REVIEW_BHM1.md`. **Nothing here is an external audit or certification.**

## Authentication and sessions
* **Passwords**: BCrypt (strength 12 in prod, ≥10 enforced at start-up), minimum-strength policy on registration/reset/change. Login errors are generic
  (`INVALID_CREDENTIALS`) and take the same path for unknown e-mail and wrong password.
* **Lockout**: 5 failed logins lock the account for 15 minutes (`bulkmate.security.max-failed-logins`, `lock-duration`); success resets the counter.
* **Access tokens**: JWT HS256 (Nimbus), 15 minutes, issuer-checked, validated with the injected clock and zero skew. **Roles are not in the token.**
  `UserJwtAuthenticationConverter` reloads the user on every request, so suspension, deactivation, role changes and `tokensValidAfter` take effect immediately.
* **Refresh tokens**: opaque 256-bit random values, only a SHA-256 hash is stored, rotated on every use inside a *family*. Re-presenting a rotated token
  (theft/replay) revokes the whole family. Logout, logout-all, password change/reset revoke refresh tokens.
* **Reset / verification tokens**: single-use, hashed at rest, expiring; the forgot-password endpoint always answers 204.
* **E-mail verification** is required to create or join a group (`bulkmate.security.require-email-verification`, default on).
* **MFA (TOTP, RFC 6238)** for privileged accounts: enrol with `POST /auth/mfa/enroll` + `/confirm`; the secret is encrypted at rest (AES-256-GCM, `MFA_ENCRYPTION_KEY`), a code is accepted once (the last used 30-second step is stored, so a captured code cannot be replayed), repeated wrong codes lock the factor for 5 minutes. There are no recovery codes: a lost device is recovered by a SUPER_ADMIN (see below). With `require-admin-mfa` (production start-up refuses `false`) an ADMIN/SUPER_ADMIN access token only reaches `/api/v1/admin/**` if its session presented a second factor; the flag travels with the refresh-token family, so a refreshed session stays verified and a new password login does not. A SUPER_ADMIN can reset another user's MFA (audited).
* **Admin sessions**: access tokens for administrators live at most 10 minutes.
* **Security events**: `LOGIN_FAILED`, `ACCOUNT_LOCKED`, `LOGIN_BLOCKED_LOCKED`, `LOGIN_NEW_IP` (a signal, not a block), `LOGIN_IP_SPRAY` (one address failing against many accounts; in-memory, per instance), `REFRESH_TOKEN_REUSE_DETECTED`, `MFA_*` go to the audit log (own transaction, survives a rolled-back request), the `bulkmate.security.events{type}` counter and the `SECURITY` logger.

## Authorization
Default-deny: everything except an explicit allow-list (login/register/refresh, public catalog, group and delivery-zone reads, liveness/readiness health, Swagger when enabled, payment
webhooks, WebSocket handshake) requires a valid token. `/api/v1/admin/**` and `/actuator/**` need `ADMIN`/`SUPER_ADMIN`; changing platform settings and granting/removing
administrator roles need `SUPER_ADMIN`. Object-level checks are in the services: a commitment, payment, order or notification that is not yours is a **404**
(not 403) so ids cannot be probed; group management needs organizer-or-admin; fulfilment actions need organizer, the group's supplier, or admin; drafts are invisible
to everyone but their organizer/admins. Sorting is whitelisted per endpoint and `LIKE` input is escaped.

## Input and output
Bean-validation on every request body; unknown JSON fields are ignored, not bound to entities (entities are never serialised — DTO records only). Errors use one shape
(`ApiError`) and never include stack traces, SQL or internal messages (`server.error.include-*` off, generic 500). Request bodies are capped at 1 MiB
(`RequestSizeLimitFilter`, including chunked uploads); page size is capped at 100. Responses carry `X-Request-Id`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Cache-Control: no-store` and, under `/api`, `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`. HSTS is added by Spring Security only on requests it sees as HTTPS, so terminate TLS at a proxy that sets it. CORS is an explicit allow-list
(`CORS_ALLOWED_ORIGINS`), no credentials, CSRF disabled because the API is stateless and cookie-free.

## Rate limiting
Redis fixed-window counters, per user for authenticated traffic and per client IP otherwise: auth endpoints 20/min, product ingestion 10/min, webhooks 600/min,
everything else 300/min; `429` with `Retry-After`. If Redis is unreachable the limiter falls back to per-instance in-memory counters (fails open on a per-node basis rather than
rejecting all traffic). Behind a proxy, set `FORWARD_HEADERS_STRATEGY=framework` **only** if the proxy overwrites `X-Forwarded-For`.

## SSRF and outbound fetching (product URL ingestion)
All outbound requests for product pages go through `SafeHttpFetcher`:
* `http`/`https` only; no user-info; ports 80/443 only; length-limited URLs; IDN converted to punycode; obfuscated numeric IPv4 (`2130706433`, `0x7f.1`, octal) rejected.
* Blocked destinations: loopback, link-local (incl. cloud metadata `169.254.169.254`, `fd00:ec2::254`), RFC1918, CGNAT, multicast, unspecified, IPv4-mapped IPv6, `localhost`/`.local`/`.internal`.
* **DNS-rebinding defence**: validation happens inside the HTTP client's `DnsResolver` — the addresses that are checked are exactly the ones connected to; a host with *any* non-public answer is refused.
* Every redirect hop is re-validated (max 4), https→http downgrades refused, loops detected.
* Connect/read/total timeouts, response size cap on the **decoded** stream (gzip bombs), content-type allow-list, no cookies, no proxies, safe HTML parsing (jsoup, no script execution).
* **Politeness**: `robots.txt` is honoured per RFC 9309 on every hop (4xx = allow, 5xx/unreachable = disallow). 401/403/429/451/503 are reported as `BLOCKED_BY_SITE` and never retried or worked around.
  No CAPTCHA, login wall or anti-bot measure is bypassed, and no credentials are used to scrape.
* `bulkmate.fetch.trusted-hosts` exists for local test stores and **must be empty in production** (start-up refuses otherwise).

## Payments and money
Webhooks: HMAC-SHA256 over the raw body with constant-time comparison; dedupe by `(provider, event_id)`; amount/currency/merchant reference verified against the intent; late and duplicate payments
refunded automatically; refunds capped (service check and database trigger) and idempotent; every capture and refund is posted to an immutable, balanced ledger (`FINANCIAL_LEDGER.md`). Money is `BigDecimal` with explicit rounding; a database trigger caps allocations; partial unique indexes enforce one live
commitment per user and one live purchase order per group. **No card/bank data ever touches this service** (a real provider's hosted checkout is assumed). See PAYMENT_FLOW.md.

## Secrets, logging, audit
* No secrets in git. `JWT_SECRET` has no default outside the `dev` profile (≥32 chars, must not contain `dev-only` in prod). `.env` is git-ignored; `.env.example` holds placeholders only.
* A Logback converter redacts bearer tokens, `password/secret/token/api_key/authorization/signature` pairs and e-mail addresses from every log line. Passwords, tokens and webhook bodies are never logged.
* `audit_logs` records security- and money-relevant actions (registration, role/status changes, group lifecycle, quote acceptance, purchase orders, refunds resolution, settings) with actor and client IP.
* Fraud flags (amount mismatch) are stored for admin review.
* Production start-up (`StartupGuards`) refuses: simulated payments/suppliers, dev endpoints/seed, trusted fetch hosts, `dev-only` secrets, weak bcrypt, `require-admin-mfa=false`, a weak or `dev-only` MFA key, and an enabled payment provider that is not production-environment, lacks https URLs or credentials.
* Admin actions that change state are audited (including refund retry and the manual sweep/reconcile triggers). The outbox stores no secrets, MSISDNs or e-mail addresses in payloads, and its error text is redacted and length-limited.

## WebSocket
`/ws` (STOMP). `CONNECT` must carry `Authorization: Bearer <access token>` (validated against the database like REST). Allowed subscriptions: `/topic/groups/{id}` for non-draft groups (aggregate numbers only)
and the caller's own `/user/queue/notifications`. Clients cannot `SEND`. Tested in `WebSocketSecurityIT`.

## Not implemented / known gaps
* MFA exists for administrators and is optional for other users; there is no device/session management UI, no CAPTCHA on registration (rate limiting only), no breached-password check, no WebAuthn.
* `/actuator/metrics` and `/actuator/prometheus` need an admin token; there is no separate management port, so a stock Prometheus scraper cannot reach them without a proxy.
* HS256 with a single signing key (rotation requires a restart and invalidates sessions); consider RS256 + JWKS if other services must verify tokens.
* Access tokens are stateless: a stolen token works until expiry (≤15 min) unless the user is suspended or `tokensValidAfter` is bumped.
* No PII encryption at rest beyond database/volume encryption (delivery addresses are stored in clear in `commitments`/`orders` JSONB).
* No malware scanning (no file uploads exist). No WAF; put one in front of a public deployment.
* Dependency scanning and SBOM are not wired into the build (a one-off container scan was run for BHM-1; see `SECURITY_REVIEW_BHM1.md`).
