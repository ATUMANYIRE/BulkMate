// End-to-end check of the demo journey in headless Chrome (DevTools protocol, no dependencies).
// Needs a FRESH `demo/start-demo.sh` running. It changes the demo data, so restart the demo before presenting.
//   node demo/e2e.mjs [screenshot-dir]
import { spawn } from 'node:child_process';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const BASE = process.env.BASE ?? 'http://localhost:3000';
const PASSWORD = process.env.DEMO_PASSWORD ?? 'DevPassword-123';
const SHOTS = process.argv[2];
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
const profile = mkdtempSync(join(tmpdir(), 'bulkmate-e2e-'));
const chrome = spawn(process.env.CHROME ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  ['--headless=new', '--remote-debugging-port=0', `--user-data-dir=${profile}`, '--no-first-run', 'about:blank'], { stdio: ['ignore', 'ignore', 'pipe'] });
const port = await new Promise((resolve, reject) => {
  chrome.stderr.on('data', (d) => { const m = String(d).match(/ws:\/\/127\.0\.0\.1:(\d+)/); if (m) resolve(m[1]); });
  chrome.on('exit', () => reject(new Error('Chrome exited')));
});
const target = (await (await fetch(`http://127.0.0.1:${port}/json`)).json()).find((t) => t.type === 'page');
const ws = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((r) => { ws.onopen = r; });
let id = 0;
const pending = new Map(), problems = [];
ws.onmessage = ({ data }) => {
  const m = JSON.parse(data);
  if (m.id) { pending.get(m.id)(m); pending.delete(m.id); }
  if (m.method === 'Runtime.exceptionThrown') problems.push(m.params.exceptionDetails.exception?.description);
  if (m.method === 'Runtime.consoleAPICalled' && m.params.type === 'error') problems.push(m.params.args.map((a) => a.value ?? a.description).join(' '));
};
const cdp = (method, params = {}) => new Promise((resolve) => { pending.set(++id, resolve); ws.send(JSON.stringify({ id, method, params })); });
const js = async (expression) => {
  const r = await cdp('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
  if (r.result.exceptionDetails) throw new Error(r.result.exceptionDetails.exception.description);
  return r.result.result.value;
};
await cdp('Runtime.enable');
await cdp('Page.enable');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(what, expression) {
  for (let i = 0; i < 100; i++) { if (await js(expression).catch(() => false)) return; await sleep(100); }
  throw new Error(`Timed out: ${what}\n--- page ---\n${await js('document.body.innerText')}`);
}
const sees = (text) => waitFor(`text "${text}"`, `document.body.innerText.toLowerCase().includes(${JSON.stringify(text.toLowerCase())})`);
const absent = async (text) => { if (await js(`document.body.innerText.toLowerCase().includes(${JSON.stringify(text.toLowerCase())})`)) throw new Error(`should not show "${text}"`); };
// in-app navigation like a user's clicks; a full load costs a token refresh, and auth is limited to 20/min
const goto = async (path, reload = false) => {
  if (!reload && (await js('location.origin')) === BASE) await js(`history.pushState(null, '', ${JSON.stringify(path)}); dispatchEvent(new PopStateEvent('popstate'))`);
  else await cdp('Page.navigate', { url: BASE + path });
  await sleep(150);
  await waitFor('app ready', `document.readyState === 'complete' && !!document.querySelector('main') && !document.querySelector('.spinner')`);
};
const click = async (text, scope = 'main') => {
  const sel = `[...document.querySelectorAll('${scope} a, ${scope} button, ${scope} summary')].find(e => e.textContent.trim().includes(${JSON.stringify(text)}) && !e.disabled)`;
  await waitFor(`clickable "${text}"`, `!!(${sel})`);
  await js(`(${sel}).click()`);
};
/** Set a form control the way React notices. */
const fill = async (selector, value) => {
  await waitFor(`control ${selector}`, `!!document.querySelector(${JSON.stringify(selector)})`);
  await js(`(() => { const e = document.querySelector(${JSON.stringify(selector)}); const set = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e), 'value').set; set.call(e, ${JSON.stringify(String(value))}); e.dispatchEvent(new Event('input', {bubbles:true})); e.dispatchEvent(new Event('change', {bubbles:true})); })()`);
};
const viewport = (width, height, mobile) => cdp('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 1, mobile });
const shot = async (name) => {
  if (!SHOTS) return;
  await sleep(300);
  const { result } = await cdp('Page.captureScreenshot', { captureBeyondViewport: true });
  writeFileSync(join(SHOTS, `${name}.png`), Buffer.from(result.data, 'base64'));
};
const login = async (who) => {
  await goto('/login');
  await fill('input[name=email]', `${who}@demo.bulkmate.local`);
  await fill('input[name=password]', PASSWORD);
  await click('Sign in');
  await waitFor('sign-in result', `/Hello,|Too many requests/.test(document.body.innerText)`);
  if (await js(`document.body.innerText.includes('Too many requests')`)) { // the backend's auth limit; wait out the window
    await sleep(61_000);
    await click('Sign in');
    await sees('Hello,');
  }
};
const openOrder = async () => { await waitFor('order row', `!!document.querySelector('main a[href^="/orders/"]')`); await js(`document.querySelector('main a[href^="/orders/"]').click()`); };
const signOut = async () => { await goto('/dashboard'); await click('Sign out'); await sees('Buy Together'); };

let failed = 0;
const step = async (name, fn) => {
  try { await fn(); console.log(`ok    ${name}`); }
  catch (e) { failed++; console.log(`FAIL  ${name}\n      ${e.message.slice(0, 900)}`); }
};
let riceUrl, pages;

await viewport(1280, 900, false);
const body = () => js('document.body.innerText');
const openGroup = async (name) => {
  await goto('/groups');
  await waitFor(`group card ${name}`, `[...document.querySelectorAll('a.product')].some(a => a.innerText.includes(${JSON.stringify(name)}))`);
  await js(`[...document.querySelectorAll('a.product')].find(a => a.innerText.includes(${JSON.stringify(name)})).click()`);
  await sees('Invite friends');
};
const book = async (qty) => { await fill('form input[type=number]', qty); await click('Book now'); await sees('No money is taken now'); await click('Confirm booking'); await sees('Your booking'); };

await step('home shows products fetched from real stores, and what is filling up', async () => {
  await goto('/'); await sees('Buy Together'); await sees('Filling up now'); await sees('Samsung Galaxy A17'); await sees('Jordan Phone Store'); await sees('Gizmocean'); await sees('2 left');
  // photos load lazily: scroll each into view, then every one must have rendered
  await js(`(async () => { for (const i of document.querySelectorAll('a.product img')) { i.scrollIntoView(); await new Promise(r => setTimeout(r, 60)); } scrollTo(0, 0); })()`);
  await waitFor('every store photo renders', `[...document.querySelectorAll('a.product img')].every(i => i.complete && i.naturalWidth > 0)`);
  await waitFor('no placeholder', `!document.querySelector('a.product .placeholder')`);
  await shot('01-home');
});
await step('shop: search, category and store filters', async () => {
  await goto('/products'); await fill('input[type=search]', 'iphone'); await click('Search'); await waitFor('only iphones', `[...document.querySelectorAll('a.product h3')].length >= 1 && [...document.querySelectorAll('a.product h3')].every(h => /iphone/i.test(h.textContent))`);
  await fill('input[type=search]', 'zzzz'); await click('Search'); await sees('No products match');
  await goto('/products?store=gizmocean.com'); await sees('From Gizmocean'); await waitFor('gizmocean only', `[...document.querySelectorAll('.store')].length > 0 && [...document.querySelectorAll('.store')].every(e => e.textContent === 'Gizmocean')`);
  await goto('/products'); await waitFor('categories', `document.querySelectorAll('select option').length > 5`);
  await js(`(() => { const s = document.querySelector('select'); const o = [...s.options].find(o => o.text === 'Phones'); Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(s, o.value); s.dispatchEvent(new Event('change', {bubbles:true})); })()`);
  await sees('Samsung Galaxy A17'); await waitFor('no appliances', `!document.body.innerText.includes('Refrigerator')`); await shot('02-shop');
});
await step('product page: photo, store link, remaining, tiers, share, target disclaimer', async () => {
  await openGroup('Galaxy A17'); await sees('2 left'); await sees('8 of 10 booked'); await sees('View on Jordan Phone Store'); await sees('not an offer from Jordan Phone Store'); await sees('Sign in to book');
  await waitFor('share link', `document.querySelector('input[aria-label="Group link"]').value.endsWith(location.pathname)`);
  await waitFor('whatsapp link', `!!document.querySelector('a[href^="https://wa.me/?text="]')`);
  riceUrl = await js('location.pathname'); await shot('03-product');
});
await step('wrong password gives a readable error', async () => {
  await goto('/login'); await fill('input[name=email]', 'aline@demo.bulkmate.local'); await fill('input[name=password]', 'wrong-password-1'); await click('Sign in');
  await waitFor('alert', `!!document.querySelector('[role=alert]')`);
});
await step('sign in returns to the product; session survives a reload', async () => {
  await goto(`/login?next=${riceUrl}`); await fill('input[name=email]', 'aline@demo.bulkmate.local'); await fill('input[name=password]', PASSWORD); await click('Sign in');
  await sees('Book yours'); await goto(riceUrl, true); await sees('Book yours');
});
await step('book 2 -> target reached -> price locks -> payment pending, not charged', async () => {
  await book(2); await sees('Target reached'); await sees('10 of 10 booked'); await sees('Payment pending. You have not been charged.'); await sees('(locked)'); await absent('Cancel booking'); await shot('04-booked');
});
await step('someone who booked earlier is notified', async () => {
  await signOut(); await login('bob'); await waitFor('unread badge', `!!document.querySelector('.dot')`);
  await goto('/notifications'); await sees('Someone booked 2'); await sees('The target is reached'); await sees('you have not been charged'); await shot('05-notifications');
});
await step('a friend opens the shared link, signs up and books; the others get a pop-up', async () => {
  await signOut(); await login('bob'); await openGroup('iPhone 16'); await sees('5 left'); const shared = await js('location.pathname');
  await signOut(); await goto(`/register?next=${shared}`); await fill('input[name=displayName]', 'Demo Friend'); await fill('input[name=email]', `friend${Date.now()}@demo.bulkmate.local`); await fill('input[name=password]', PASSWORD);
  await click('Create account'); await sees('Book yours'); await book(1); await sees('4 left');
  await signOut(); await login('diane'); await waitFor('unread badge', `!!document.querySelector('.dot')`); await goto('/notifications'); await sees('4 still needed');
});
await step('a new booking pops up on screen without reloading', async () => {
  await goto('/'); await waitFor('bell ready', `!!document.querySelector('.bell')`); await sleep(1500);
  // carol books the fridge group, where diane is not; book into diane's iPhone group as carol through the API
  await js(`(async () => { const t = await (await fetch('/api/v1/auth/login', {method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({email:'carol@demo.bulkmate.local', password: ${JSON.stringify(PASSWORD)}})})).json();
    const g = (await (await fetch('/api/v1/groups?status=OPEN&size=50')).json()).items.find(g => g.title.includes('iPhone 16'));
    await fetch('/api/v1/groups/' + g.id + '/commitments', {method:'POST', headers:{'Content-Type':'application/json', Authorization:'Bearer ' + t.accessToken}, body: JSON.stringify({quantity: 1})}); })()`);
  for (let i = 0; i < 150 && !(await js(`!!document.querySelector('.toast')`)); i++) await sleep(100);
  if (!(await js(`!!document.querySelector('.toast')`))) throw new Error('no pop-up within 15 s: ' + (await body()).slice(0, 200));
  await sees('3 still needed'); await shot('06-toast');
  if (!(await js(`(() => { const t = document.querySelector('.toast'), r = t.getBoundingClientRect(); return t.scrollWidth <= t.clientWidth && r.right <= innerWidth && r.bottom <= innerHeight; })()`))) throw new Error('pop-up text is cut off');
});
await step('nobody has grouped a product yet: start a group and book in one step', async () => {
  await goto('/products?q=S25'); await click('S25'); await sees('Start a group and book');
  await fill('input[name=qty]', 1); await fill('input[name=target]', 5); await click('Start group and book'); await sees('Your booking'); await sees('4 left');
});
await step('change and cancel a booking', async () => {
  await fill('input[aria-label="New quantity"]', 3); await click('Update quantity'); await sees('2 left'); await click('Cancel booking'); await click('Yes, cancel it'); await sees('Book yours'); await sees('5 left');
});
await step('organiser tools: participants and cancel group', async () => {
  await click('Show participants'); await sees('No participants yet'); await click('Cancel group'); await click('Yes, cancel the group'); await sees('did not go ahead');
});
await step('paste a store link to add a product', async () => {
  await goto('/'); await fill('#store-url', 'https://jordanphonestore.rw/product/samsung-galaxy-a17/'); await click('Fetch product'); await waitFor('on the product page', `location.pathname.startsWith('/products/')`); await sees('View on Jordan Phone Store'); await sees('Your booking');
  await goto('/'); await fill('#store-url', 'http://127.0.0.1:8080/actuator/health'); await click('Fetch product'); await waitFor('private address refused', `!!document.querySelector('.linkbox [role=alert]')`);
});
await step('dashboard and order: simulated label, report a problem', async () => {
  await signOut(); await login('aline'); await sees('My bookings'); await sees('Payment pending · not charged'); await sees('simulated payment'); await shot('07-dashboard');
  await openOrder(); await sees('its payment was simulated'); await sees('Allocated to you');
  await click('Report a problem'); await fill('textarea[name=description]', 'Demo check: box is dented'); await click('Send report'); await sees('Demo check: box is dented');
});
await step('account: add a delivery address', async () => {
  await goto('/dashboard'); await click('Add an address'); await fill('input[name=recipientName]', 'Demo Aline'); await fill('input[name=line1]', 'KG 11 Ave (demo)'); await click('Save address'); await sees('KG 11 Ave (demo)');
});
await step('ordinary users get no admin page', async () => { await goto('/admin'); await sees('This area is for administrators'); await absent('Operations'); });
await step('receipt confirmation', async () => { await signOut(); await login('bob'); await openOrder(); await click('I received my order'); await sees('Delivered'); });
await step('administrator sees the operations view', async () => { await signOut(); await login('admin'); await click('Admin', 'header'); await sees('Operations'); await sees('Demo check: box is dented'); });
await step('unknown route and unknown group fail cleanly', async () => {
  await goto('/nope'); await sees('Page not found'); await goto('/groups/00000000-0000-0000-0000-000000000000'); await sees('not found');
});
await step('no horizontal overflow at 360, 390, 768 and 1024 px', async () => {
  const bad = [];
  for (const who of ['aline', 'admin']) {
    await viewport(1280, 900, false); await signOut(); await login(who);
    const pages = ['/', '/products', '/groups', riceUrl, '/dashboard', '/notifications', '/login', '/register'];
    if (who === 'aline') { await goto('/dashboard'); await openOrder(); await sees('Allocated to you'); pages.push(await js('location.pathname')); }
    for (const [w, h] of [[360, 740], [390, 844], [768, 1024], [1024, 768]]) {
      await viewport(w, h, w < 800);
      for (const p of pages) {
        await goto(p); await sleep(150);
        const width = await js('document.documentElement.scrollWidth');
        if (width > w) bad.push(`${who} ${p} @${w}: ${width}px`);
        if (w === 390 && who === 'aline') await shot(`mobile-${p.split('/')[1] || 'home'}${p.split('/')[2] ? '-detail' : ''}`);
      }
    }
  }
  if (bad.length) throw new Error(bad.join(', '));
});
await step('no uncaught errors in the browser', async () => {
  // failed HTTP requests are expected above (wrong password, unverified, 404) and are logged by Chrome, not by the app
  if (problems.length) throw new Error(problems.join('\n'));
});

ws.close();
chrome.kill();
await new Promise((r) => chrome.on('exit', r));
rmSync(profile, { recursive: true, force: true, maxRetries: 5 });
console.log(failed ? `\n${failed} step(s) failed` : '\nAll steps passed');
process.exit(failed ? 1 : 0);
