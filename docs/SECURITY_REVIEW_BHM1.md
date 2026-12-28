# Security review - BHM-1 hardening pass

**This is an engineering self-review by the people (and tools) who changed the code. It is not an external audit, a penetration test or a certification, and nothing here should be quoted as one.** It records what was examined, what was found, what was changed, what was verified and how, and what remains open. Dates: 2026-12-23 to 2026-12-24.

How findings are classified: **Fixed** (changed and covered by a test or a measurement), **Added** (a new control, tested), **Open** (known, not fixed, with the reason), **Not verified** (cannot be checked here).

## 1. Scope and method

Reviewed by reading the code and configuration, running the automated suite (`./gradlew test`), probing the running Docker stack with `curl` and k6, and scanning with Trivy (container OS packages; the resolved dependency list). Areas from the brief: JWT, refresh rotation, password hashing and recovery, lockout, authorization / IDOR, admin operations, webhooks, SSRF, CORS, rate limiting, validation, logging, secrets, Docker, production guards. Not covered: infrastructure outside this repository (TLS termination, firewalls, secret manager, backups), real payment providers, mobile/web clients.

## 2. Findings

### Fixed or added in this pass

| # | Area | Finding | Change | Evidence |
|---|---|---|---|---|
| S1 | Admin | Four state-changing admin triggers wrote no audit record: refund retry (`POST /admin/refunds/{id}/retry`), manual deadline sweep, payment reconciliation, ledger reconciliation | each now records `REFUND_RETRY_REQUESTED`, `ADMIN_SWEEP_TRIGGERED`, `PAYMENT_RECONCILIATION_TRIGGERED`, `LEDGER_RECONCILIATION_TRIGGERED` with the actor | `FailureInjectionIT` asserts the first and last. A static pass over the other admin mutations found them audited through their services (users, roles, suppliers, settings, categories, providers, fraud/dispute/exception resolution, outbox replay, discrepancies, settlements, delivery zones, group cancellation, MFA reset) |
| S2 | Headers | API responses had no `Content-Security-Policy` | `default-src 'none'; frame-ancestors 'none'` on every `/api/**` response (Swagger UI lives elsewhere and is unaffected; it is off in production) | `SecurityHardeningIT`; seen on the running stack with `curl` |
| S3 | Admin accounts | No second factor | **Added**: TOTP (RFC 6238) - secret encrypted with AES-256-GCM (`MFA_ENCRYPTION_KEY`), a code is accepted once (replay-proof), 5 wrong codes lock the factor for 5 minutes, SUPER_ADMIN can reset it (audited). With `require-admin-mfa`, `/api/v1/admin/**` and `/actuator/**` need a session that presented a code; the flag lives on the refresh-token family so refreshing keeps it and a fresh password login does not. Production start-up refuses `require-admin-mfa=false` | `MfaIT` (enrolment, encrypted secret, one-time codes, lockout, reset), `AdminMfaEnforcementIT`, `TotpTest`, `StartupGuardsTest` |
| S4 | Admin sessions | Admin access tokens lived as long as everyone's (15 min) | at most 10 minutes (`admin-access-ttl`) | `AdminMfaEnforcementIT` sets the property; the 10-minute cap itself is configuration and was not separately asserted |
| S5 | Monitoring | No record of security-relevant events beyond failed-login counters | **Added** `SecurityEvents`: `LOGIN_FAILED`, `ACCOUNT_LOCKED`, `LOGIN_BLOCKED_LOCKED`, `LOGIN_NEW_IP` (privileged accounts flagged), `LOGIN_IP_SPRAY` (one address failing against 4+ accounts in 10 min), `REFRESH_TOKEN_REUSE_DETECTED`, `MFA_*`. Each goes to the audit log (own transaction, survives a rolled-back request), the `bulkmate.security.events{type}` counter and the `SECURITY` logger. No passwords, tokens or codes in details | `MfaIT` asserts `LOGIN_FAILED` and `MFA_FAILED` (counter + audit row) and `MFA_RESET`; `LoginAnomalyDetectorTest` covers the spray rule. The emission of `ACCOUNT_LOCKED`, `LOGIN_NEW_IP` and `REFRESH_TOKEN_REUSE_DETECTED` is **not** asserted by a test (the underlying lockout and reuse revocation are, in `AuthIT`) |
| S6 | Config | Production could start with an enabled payment provider that was not in production mode, had `http` URLs or no credentials | `StartupGuards` refuses all three; plus weak/`dev-only` MFA key | `StartupGuardsTest` (4 tests) |
| S7 | Money | A refund could in theory exceed what was captured under concurrency | DB trigger caps live refunds at the captured amount, on top of the service check | `GroupConcurrencyIT` (racing refunds) |
| S8 | Webhooks | Duplicate or concurrent deliveries of one event | unique `(provider, event_id)` inserted in the same transaction as the effect; 8 concurrent deliveries capture once. A forged signature is rejected with no state change | `GroupConcurrencyIT`, `PaymentWebhookIT`; load run: 470 payments, 3 deliveries each, 470 captures, every forged signature refused |
| S9 | Data exposure | The payer's mobile number (new in BHM-1) | masked in every API response (first 5 and last 3 characters visible, e.g. `+2507*****456`), never placed in outbox payloads or logs (log redaction also masks `+` phone numbers) | `MobileMoneyFlowIT`, code review |
| S10 | Dependencies | **Resolved dependency set had 42 known vulnerabilities** (13 critical, 12 high, 17 medium per Trivy's database, section 4) | patch-level overrides on the Spring Boot BOM: Tomcat 10.1.55 -> 10.1.62, Jackson 2.21.4 -> 2.21.7, Netty 4.1.135 -> 4.1.137, pgjdbc 42.7.11 -> 42.7.12, httpclient5 5.5.2 -> 5.6.4, httpcore5 5.3.6 -> 5.4.3, commons-lang3 3.17 -> 3.18, log4j 2.24.3 -> 2.25.5 (`build.gradle`). Now 13 findings (5 critical, 2 high, 6 medium), all in Spring Framework/Boot/Security/Reactor, see **O1** | Trivy re-scan; the full test suite passes with the new versions (see `DEVELOPMENT_STATUS.md`) |

### Open

| # | Risk | Why it is open |
|---|---|---|
| **O1** | **Remaining dependency CVEs in the framework itself**: Spring Framework 6.2.19 (`spring-webmvc` 3 critical, `spring-web` and `spring-beans` high), Spring Boot 3.5.16 (`CVE-2026-59414`, "authorization bypass due to mismatched path normalization", critical, **no fixed version listed**), Spring Security 6.5.11 (medium), Reactor 3.7.19 (medium). Trivy lists fixes only in Spring Framework 7.0.9 / Security 7.x / Reactor 3.8.7, i.e. a **major upgrade (Spring Boot 4)**. | A major framework upgrade is not a hardening change; it needs its own migration and test cycle. I did not read the advisories in detail or test whether this application's code paths are reachable, so the severity is the scanner database's, not mine. Until it is done treat the build as carrying these. Mitigations in place that are relevant to a path-normalization bypass: authorization is also enforced per object in the services (not only by URL patterns), `/api/v1/admin/**` additionally requires the ADMIN role and MFA, and the application sits behind a proxy in any real deployment (which should normalise paths). That is reasoning, not a test |
| O2 | Container OS packages: 19 HIGH, 0 CRITICAL findings in the Alpine 3.24 base layer (`busybox`/`busybox-binsh`/`ssl_client` 1.37.0-r31 -> -r35, `libcrypto3`/`libssl3`/`openssl` 3.5.9 -> 3.5.10, `sqlite-libs`) | fixes exist as newer Alpine package revisions: rebuild on a fresh `eclipse-temurin:21-jre-alpine` (the JVM uses its own TLS, so the OpenSSL findings are probably unreachable from the app; **not verified**). Re-scan in your pipeline before every release |
| O3 | Metrics endpoints need an admin token, so a standard Prometheus cannot scrape them; no management port | operational, documented in `OPERATIONS.md`. Safer than an open port; incomplete as monitoring |
| O4 | Login-anomaly detection (`LOGIN_IP_SPRAY`) is in memory and per instance | a distributed attack across instances is only seen per instance; move to Redis if that matters (`shortcut:` comment in the code) |
| O5 | No PII encryption at rest: delivery addresses (JSONB), the payer's mobile number and e-mail addresses are stored in clear (database/volume encryption is assumed) | field-level encryption needs a key-management decision |
| O6 | HS256 with one signing key; rotating it ends every session. Access tokens are stateless (a stolen one works for up to 15 min, 10 for admins, unless the user is suspended, which is checked on every request) | JWKS/RS256 not done |
| O7 | MFA is required only for administrators, has no recovery codes (a SUPER_ADMIN resets a lost device; if the **only** SUPER_ADMIN loses theirs, recovery needs database access) and no WebAuthn | scope |
| O8 | Authentication e-mails (verification, password reset) are sent directly, not through the outbox: an SMTP outage means the user must request another | the user is waiting for it and the token is useless if the request fails |
| O9 | Log redaction is pattern-based (bearer tokens, secret-looking key=value pairs, e-mail addresses, `+` phone numbers, Luhn-valid card numbers) and applies to messages, not to exception text | a secret in an exception message would be logged; production logs are JSON and ship the stack trace |
| O10 | No CAPTCHA or breached-password check on registration; rate limiting only. Redis outage degrades the limiter to per-instance counters | scope |
| O11 | A container secret scan was requested of Trivy but its report for that run shows "not scanned"; **no result for secrets in the image should be assumed** | I did not rerun it |
| O12 | The restore procedure and Prometheus scraping path are documented but were not exercised; WAL archiving / PITR not configured | `OPERATIONS.md` |

### Reviewed with no change needed (as far as this review could tell)

* **Passwords**: BCrypt, strength 12 in production (start-up refuses < 10), identical error and path for unknown e-mail and wrong password.
* **Lockout**: 5 failed logins lock an account for 15 minutes (`LOGIN_BLOCKED_LOCKED` events).
* **Refresh tokens**: opaque, 256-bit, stored as SHA-256 hashes, rotated in families; re-presenting a rotated token revokes the family and raises `REFRESH_TOKEN_REUSE_DETECTED`. Logout, logout-all and password changes revoke refresh tokens.
* **Authorization / IDOR**: roles are loaded from the database on every request (never from the token); another user's commitment, payment, order or notification returns 404, not 403. Admin routes need ADMIN/SUPER_ADMIN; settings and role grants need SUPER_ADMIN.
* **Validation**: bean validation on bodies, sort whitelists, `LIKE` escaping, page-size cap, 1 MiB body cap, one error shape without stack traces.
* **CORS**: explicit allow-list from configuration, no credentials; a foreign `Origin` preflight is refused (403 observed on the running stack). CSRF is disabled because the API is stateless with bearer tokens and no cookies.
* **SSRF**: unchanged; `SafeHttpFetcher` with DNS-pinned validation, redirect re-validation, size/time limits and robots.txt remain, and their tests (`UrlGuardTest` 44, `SafeHttpFetcherTest` 14, `ProductExtractionTest` 15) pass. `trusted-hosts` must be empty in production (start-up refuses otherwise).
* **Production guards**: simulated payments and suppliers, dev endpoints/seed, `dev-only` secrets, weak bcrypt, trusted hosts, MFA settings, provider configuration.
* **Docker**: non-root user, no secrets baked in, health check, SIGTERM + 45 s grace, memory limit in Compose. Ports for PostgreSQL and Redis are bound to 127.0.0.1 in Compose.
* **Secrets**: none in the repository (`.env.example` / `.env.production.example` hold placeholders; `loadtest/.env.load` holds obviously fake development values). Provider secrets are never returned by the API or logged.

## 3. Admin operation audit (static review)

Every mutating route under `/api/v1/admin/**` (about 30 mutating mappings across the admin, ledger, outbox, delivery-zone and MFA-reset controllers) was checked for (a) role, (b) an audit record. All have (a). After S1 all have (b), either directly or through the service they call. Settlement recording, discrepancy resolution and settings changes need SUPER_ADMIN. The audit log is queryable at `GET /api/v1/admin/audit-logs`. It is an application table, not a tamper-proof store: a database administrator can change it (the ledger, by contrast, is immutable by trigger).

## 4. Scan results (what was run, what it means)

**Tool:** Trivy (`aquasec/trivy:latest`, run as a container; the vulnerability database was downloaded from Trivy's public registry, no project data was uploaded). Findings are those of the scanner's database on the date of the run; severity is the database's.

| Target | Command shape | Result |
|---|---|---|
| Container image `bulkmate-load-app` (Alpine 3.24.4, 73 packages) | `trivy image --input app.tar --pkg-types os --severity HIGH,CRITICAL` | **19 HIGH, 0 CRITICAL**, all with a fixed package version available (O2) |
| Java libraries inside the image | `trivy image` on the full image could **not** be completed: it needs Trivy's Java index (about 1 GB) from a registry that did not download in this environment (progress stayed near 0 % for 10+ minutes on two mirrors) | **not scanned as an image** |
| Resolved dependency set (Gradle lockfile written by an init script outside the repository, 179 entries, all configurations including test) | `trivy fs --scanners vuln gradle.lockfile` | **before**: 13 CRITICAL, 12 HIGH, 17 MEDIUM; **after the S10 overrides**: 5 CRITICAL, 2 HIGH, 6 MEDIUM (all O1) |

Caveats: the lockfile covers test-scope libraries too (Trivy hides dev-only dependencies by default, so these are runtime-path findings); a lockfile scan reports declared versions, not whether the vulnerable code is used; the image scan's secret-scanner column was "not scanned" (O11). The scan is a point-in-time snapshot and is **not part of the build**: add it to CI (`trivy fs gradle.lockfile`, `trivy image`) rather than relying on this document.

## 5. Not verified / out of scope

Real payment providers (their signature schemes, callbacks and IP ranges); TLS and HSTS (Spring Security adds HSTS only on requests it sees as HTTPS, so set it at the proxy); the behaviour behind a real reverse proxy and `FORWARD_HEADERS_STRATEGY`; secret-manager integration; DoS resistance beyond the in-app rate limiter (put a WAF/CDN in front of anything public); mobile and web clients; the legal/regulatory side of handling Mobile Money data in Rwanda.

## 6. Conclusion

The pass closed a handful of real gaps (audit coverage, CSP, MFA, start-up guards, dependency patches) and found one large open item that is not a code change: **the Spring Framework/Boot line in use has unpatched critical findings that need a major upgrade (O1)**. Combined with the other open items and the absence of an external audit, **this build should not be called production-ready or secure**; it is a hardened base with a known list of residual risks.
