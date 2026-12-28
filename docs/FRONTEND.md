# Frontend

React 19 + TypeScript + Vite in `frontend/`. No router, state or UI library: `ui.tsx` holds a ~20-line history router and the `useLoad` / `useAction` hooks.

| File | Purpose |
|---|---|
| `src/api/client.ts` | The only `fetch`. Base URL, bearer token, single-flight refresh, errors, safe retry (reads only), idempotency keys |
| `src/api/types.ts` | TypeScript mirrors of the backend DTOs |
| `src/format.ts` | RWF formatting and the status → label mapping (`PENDING` / `PAYMENT_PENDING` always read "not charged") |
| `src/pages/` | Home, Products (shop, group buys), Group (the one product + booking page), Auth, Dashboard, Order, Notifications, Admin |

## Run
```
./demo/start-demo.sh            # everything, fresh data, products fetched from the stores: http://localhost:3000
KEEP=1 ./demo/start-demo.sh     # keep the previous data (no fetching)
SHARE=1 ./demo/start-demo.sh    # also reachable from phones on your Wi-Fi, with a random password
cd frontend && npm test && npm run build
node demo/e2e.mjs [screenshot-dir]   # full journey in headless Chrome; needs a fresh start-demo.sh
```
Needs Java 21, Node 22+, internet, and Docker (on this Mac: `colima start`, then `export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock`).
Configuration: `VITE_API_BASE_URL` (default same origin), `API_PROXY_TARGET`, and for a second copy `PROJECT`, `WEB_PORT`, `API_PORT`, `*_HOST_PORT`.

The demo turns e-mail verification **off** and raises the auth and submit rate limits. Do not copy those settings to a real deployment.

## Store products
The backend reads a product page when someone submits its link (`POST /products/submit`), honouring robots rules. Photos are loaded by the browser
from the store's own server. There is no partnership with any store: ask them before using this beyond a demonstration.

## Sessions
The API uses bearer tokens, not cookies. The access token is kept in memory; the rotating refresh token is in `sessionStorage`, so a reload keeps you
signed in and each tab has its own session. Script running on the page could read it; a production build should ship a Content-Security-Policy,
or the backend should move refresh tokens to an HttpOnly cookie.

## Not in the UI
Paying (no real provider exists), repricing consent (`SHRINK_IF_REPRICED` only), supplier portal, product submission by URL, MFA enrolment,
WebSocket updates (the product page and the notification bell poll every 8 s), reviews, disputes, and admin write actions.
Lists show the first page only (50–100 rows) except the product catalogue, which is paginated.

## Production
`npm run build` produces static files in `frontend/dist`. The host must serve `index.html` for unknown paths and proxy `/api` to the backend.
This has only been run locally through `vite preview`.

## Real e-mail (password reset)

`cp demo/mail.env.example demo/mail.env`, fill in your SMTP login (for Gmail, an App password), restart the demo, then
create an account with your real address and use "Forgot password". The link opens on the computer running the demo.
Addresses ending in `.local` (the synthetic demo accounts) are never mailed.
