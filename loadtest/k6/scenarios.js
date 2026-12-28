// BulkMate load scenarios (k6). One file, scenarios chosen with SCENARIOS=a,b,c and sized with VUS / DURATION.
//   docker run --rm --network <compose network> -v "$PWD/loadtest:/work" -e BASE_URL=http://app:8080 -e SCENARIOS=browse -e VUS=25 grafana/k6 run /work/k6/scenarios.js
// Data comes from loadtest/seed.sh (.out/fixtures.json). Everything talks to a LOCAL stack with SIMULATED payments only.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import crypto from 'k6/crypto';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://app:8080';
const SECRET = __ENV.WEBHOOK_SECRET || 'dev-only-load-webhook-secret';
const VUS = parseInt(__ENV.VUS || '10', 10);
const DURATION = __ENV.DURATION || '30s';
const WHICH = (__ENV.SCENARIOS || 'browse').split(',').map((s) => s.trim());
const fx = JSON.parse(open('/work/.out/fixtures.json'));

// 409 (already joined, group full, ...) is an expected answer under contention, not a failure
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 399 }, 409));

const serverErrors = new Counter('server_errors_5xx');
const wrongAnswers = new Counter('unexpected_answers');
const joinsAccepted = new Counter('joins_accepted');
const joinsRefused = new Counter('joins_refused_409');
const webhooksAcked = new Counter('webhooks_acknowledged');
const forgedRejected = new Counter('forged_webhooks_rejected');
const paidConfirmed = new Counter('payments_confirmed');
const confirmTime = new Trend('payment_confirmed_after_ms', true);

const PHASES = {
  browse: { exec: 'browse', executor: 'constant-vus', vus: VUS, duration: DURATION },
  search: { exec: 'search', executor: 'constant-vus', vus: VUS, duration: DURATION },
  join: { exec: 'join', executor: 'constant-vus', vus: VUS, duration: DURATION },
  commitments: { exec: 'commitments', executor: 'constant-vus', vus: VUS, duration: DURATION },
  notifications: { exec: 'notifications', executor: 'constant-vus', vus: VUS, duration: DURATION },
  admin: { exec: 'admin', executor: 'constant-vus', vus: VUS, duration: DURATION },
  // every VU joins one of a set of small groups once; each group reaches its target with the last join, from different VUs at the same time
  target: { exec: 'target', executor: 'shared-iterations', vus: VUS, iterations: VUS, maxDuration: '120s' },
  // then every VU's provider "confirms" its payment: duplicates, a forged signature, an unknown reference
  webhooks: { exec: 'webhooks', executor: 'shared-iterations', vus: VUS, iterations: VUS, startTime: '10s', maxDuration: '120s' },
};

export const options = {
  scenarios: Object.fromEntries(WHICH.map((w) => [w, PHASES[w]])),
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: { server_errors_5xx: ['count==0'], unexpected_answers: ['count==0'] },
};

const JSON_HEADERS = { 'Content-Type': 'application/json' };
const rnd = (n) => Math.floor(Math.random() * n);
const authed = (token, extra = {}) => ({ headers: Object.assign({ Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, extra) });
const me = () => fx.users[(__VU - 1) % fx.users.length];
// target and webhooks run VUS iterations each; iteration i joins as user i and iteration i of webhooks pays as user i (VU ids are not a reliable index)
const slot = () => exec.scenario.iterationInTest;
const sameUserInBoth = () => fx.users[slot() % fx.users.length];
const uuid = () => 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => { const r = (Math.random() * 16) | 0; return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16); });

function seen(res, ok, name) {
  if (res.status >= 500) serverErrors.add(1);
  const good = ok.includes(res.status);
  if (!good) {
    wrongAnswers.add(1);
    console.warn(`unexpected answer to "${name}": ${res.status} ${String(res.body).slice(0, 160)}`);
  }
  check(res, { [name]: () => good });
  return res;
}

export function setup() {
  const out = {};
  if (WHICH.includes('admin')) {
    const r = http.post(`${BASE}/api/v1/auth/login`, JSON.stringify({ email: 'admin@demo.bulkmate.local', password: 'DevPassword-123' }), { headers: JSON_HEADERS });
    out.admin = r.json('accessToken');
  }
  if (WHICH.includes('target')) {
    const per = 5, qty = 4;
    const groups = Math.ceil(VUS / per);
    const deadline = new Date(Date.now() + 14 * 24 * 3600 * 1000).toISOString();
    out.target = [];
    for (let i = 0; i < groups; i++) {
      const org = fx.orgs[i % fx.orgs.length];
      const body = { title: `Target group ${Date.now()}-${i}`, description: 'load test', variantId: fx.variants[(100 + i) % fx.variants.length], targetQuantity: per * qty, minParticipants: 1,
        currency: 'RWF', lockPolicy: 'ON_TARGET', deadline, paymentWindowHours: 24, fulfillmentType: 'PICKUP', pickupLocation: 'Kigali hub',
        tiers: [{ minQuantity: 1, unitPrice: '1000' }], publish: true };
      const r = http.post(`${BASE}/api/v1/groups`, JSON.stringify(body), authed(org.token));
      if (r.status !== 201) throw new Error(`could not create target group: ${r.status} ${r.body}`);
      out.target.push(r.json('id'));
    }
    out.qty = qty;
  }
  return out;
}

export function browse() {
  const l = seen(http.get(`${BASE}/api/v1/groups?size=20&page=${rnd(3)}`, { tags: { name: 'GET /groups' } }), [200], 'group list');
  const items = l.json('items') || [];
  if (items.length) {
    const g = items[rnd(items.length)];
    seen(http.get(`${BASE}/api/v1/groups/${g.id}`, { tags: { name: 'GET /groups/{id}' } }), [200], 'group detail');
    seen(http.get(`${BASE}/api/v1/groups/${g.id}/progress`, { tags: { name: 'GET /groups/{id}/progress' } }), [200], 'group progress');
  }
  seen(http.get(`${BASE}/api/v1/products?size=20`, { tags: { name: 'GET /products' } }), [200], 'product list');
  seen(http.get(`${BASE}/api/v1/categories`, { tags: { name: 'GET /categories' } }), [200], 'categories');
  sleep(0.2 + Math.random() * 0.4);
}

const TERMS = ['rice', 'sugar', 'cooking oil', 'bulk', 'group 1', 'load', 'zzz-no-match'];
export function search() {
  const q = encodeURIComponent(TERMS[rnd(TERMS.length)]);
  seen(http.get(`${BASE}/api/v1/groups?q=${q}&size=20`, { tags: { name: 'GET /groups?q' } }), [200], 'search');
  seen(http.get(`${BASE}/api/v1/groups?status=OPEN&size=20&sort=committedQuantity,desc`, { tags: { name: 'GET /groups?status&sort' } }), [200], 'filtered list');
  sleep(0.2 + Math.random() * 0.4);
}

export function join() {
  const u = me();
  const g = fx.groups[(__VU * 7 + __ITER) % fx.groups.length];
  const r = seen(http.post(`${BASE}/api/v1/groups/${g}/commitments`, JSON.stringify({ quantity: 1 + rnd(3) }), Object.assign(authed(u.token, { 'Idempotency-Key': uuid() }), { tags: { name: 'POST /groups/{id}/commitments' } })), [201, 409], 'join');
  if (r.status === 201) {
    joinsAccepted.add(1);
    const id = r.json('id');
    if (Math.random() < 0.5) seen(http.patch(`${BASE}/api/v1/commitments/${id}`, JSON.stringify({ quantity: 1 + rnd(5) }), Object.assign(authed(u.token), { tags: { name: 'PATCH /commitments/{id}' } })), [200], 'change quantity');
    if (Math.random() < 0.5) seen(http.del(`${BASE}/api/v1/commitments/${id}`, null, Object.assign(authed(u.token), { tags: { name: 'DELETE /commitments/{id}' } })), [200, 204], 'withdraw');
  } else joinsRefused.add(1);
  sleep(0.1 + Math.random() * 0.3);
}

export function commitments() {
  const u = me();
  const g = fx.groups[(__VU + 3 * __ITER) % fx.groups.length];
  const r = seen(http.post(`${BASE}/api/v1/groups/${g}/commitments`, JSON.stringify({ quantity: 2 }), Object.assign(authed(u.token, { 'Idempotency-Key': uuid() }), { tags: { name: 'POST /groups/{id}/commitments' } })), [201, 409], 'join');
  if (r.status === 201) {
    joinsAccepted.add(1);
    const id = r.json('id');
    for (let i = 0; i < 3; i++) seen(http.patch(`${BASE}/api/v1/commitments/${id}`, JSON.stringify({ quantity: 1 + rnd(6) }), Object.assign(authed(u.token), { tags: { name: 'PATCH /commitments/{id}' } })), [200], 'change quantity');
    seen(http.get(`${BASE}/api/v1/commitments/${id}`, Object.assign(authed(u.token), { tags: { name: 'GET /commitments/{id}' } })), [200], 'read commitment');
    seen(http.del(`${BASE}/api/v1/commitments/${id}`, null, Object.assign(authed(u.token), { tags: { name: 'DELETE /commitments/{id}' } })), [200, 204], 'withdraw');
  } else joinsRefused.add(1);
  seen(http.get(`${BASE}/api/v1/commitments?size=20`, Object.assign(authed(u.token), { tags: { name: 'GET /commitments' } })), [200], 'my commitments');
  sleep(0.1 + Math.random() * 0.3);
}

export function notifications() {
  const u = me();
  seen(http.get(`${BASE}/api/v1/notifications?size=20`, Object.assign(authed(u.token), { tags: { name: 'GET /notifications' } })), [200], 'notifications');
  seen(http.get(`${BASE}/api/v1/notifications/unread-count`, Object.assign(authed(u.token), { tags: { name: 'GET /notifications/unread-count' } })), [200], 'unread count');
  if (Math.random() < 0.1) seen(http.post(`${BASE}/api/v1/notifications/read-all`, null, Object.assign(authed(u.token), { tags: { name: 'POST /notifications/read-all' } })), [200, 204], 'read all');
  sleep(0.2 + Math.random() * 0.4);
}

export function admin(data) {
  const p = authed(data.admin);
  for (const path of ['overview', 'groups', 'categories', 'suppliers']) {
    seen(http.get(`${BASE}/api/v1/admin/analytics/${path}`, Object.assign({}, p, { tags: { name: `GET /admin/analytics/${path}` } })), [200], `analytics ${path}`);
  }
  seen(http.get(`${BASE}/api/v1/admin/outbox/stats`, Object.assign({}, p, { tags: { name: 'GET /admin/outbox/stats' } })), [200], 'outbox stats');
  seen(http.get(`${BASE}/api/v1/admin/ledger/balances`, Object.assign({}, p, { tags: { name: 'GET /admin/ledger/balances' } })), [200], 'ledger balances');
  sleep(0.3 + Math.random() * 0.5);
}

export function target(data) {
  const u = sameUserInBoth();
  const g = data.target[slot() % data.target.length];
  const r = seen(http.post(`${BASE}/api/v1/groups/${g}/commitments`, JSON.stringify({ quantity: data.qty }), Object.assign(authed(u.token, { 'Idempotency-Key': uuid() }), { tags: { name: 'POST /groups/{id}/commitments (target)' } })), [201], 'join a target group');
  if (r.status === 201) joinsAccepted.add(1);
}

function signed(body) {
  return { headers: { 'Content-Type': 'application/json', 'x-bulkmate-signature': crypto.hmac('sha256', SECRET, body, 'hex') } };
}

export function webhooks() {
  const u = sameUserInBoth();
  let mine = [];
  for (let i = 0; i < 40 && mine.length === 0; i++) {      // wait for the group to lock (a few seconds at most)
    const r = http.get(`${BASE}/api/v1/commitments?size=50`, Object.assign(authed(u.token), { tags: { name: 'GET /commitments' } }));
    mine = (r.json('items') || []).filter((c) => c.status === 'PAYMENT_PENDING');
    if (mine.length === 0) sleep(0.5);
  }
  for (const c of mine) {
    const body = JSON.stringify({ eventId: `evt_${uuid()}`, type: 'payment.succeeded', transactionId: `lt_${uuid().slice(0, 12)}`, amount: c.cost.total, currency: 'RWF', merchantReference: `pi:${c.id}` });
    const t0 = Date.now();
    for (let i = 0; i < 3; i++) {                           // the provider delivers the same event three times
      const r = http.post(`${BASE}/api/v1/payments/webhooks/SIMULATED`, body, Object.assign(signed(body), { tags: { name: 'POST /payments/webhooks' } }));
      seen(r, [200], 'webhook acknowledged');
      if (r.status === 200) webhooksAcked.add(1);
    }
    const forged = http.post(`${BASE}/api/v1/payments/webhooks/SIMULATED`, body, { headers: { 'Content-Type': 'application/json', 'x-bulkmate-signature': '0'.repeat(64) }, responseCallback: http.expectedStatuses(400, 401), tags: { name: 'POST /payments/webhooks (forged)' } });
    if (seen(forged, [400, 401], 'forged webhook rejected').status < 500) forgedRejected.add(1);
    for (let i = 0; i < 20; i++) {
      const g = http.get(`${BASE}/api/v1/commitments/${c.id}`, Object.assign(authed(u.token), { tags: { name: 'GET /commitments/{id}' } }));
      if (g.json('status') === 'PAID') { paidConfirmed.add(1); confirmTime.add(Date.now() - t0); break; }
      sleep(0.25);
    }
  }
}
