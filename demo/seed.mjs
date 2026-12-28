// Demo data for BulkMate. Run by start-demo.sh against a FRESH local dev database.
// Products, prices and photos are fetched by the backend from real shops' public product pages (needs internet).
// Everything else is synthetic: people, bookings, group target prices and payments (SIMULATED provider).
import { execFileSync } from 'node:child_process';

const API = (process.env.API ?? 'http://localhost:8080') + '/api/v1';
export const PASSWORD = process.env.DEMO_PASSWORD ?? 'DevPassword-123';
const ADMIN = 'admin@demo.bulkmate.local';

const sql = (statement) => execFileSync('docker', ['compose', '-p', process.env.PROJECT ?? 'bulkmate-demo', 'exec', '-T', 'postgres', 'psql', '-v', 'ON_ERROR_STOP=1', '-q', '-U', 'bulkmate', '-d', 'bulkmate'],
  { input: statement, stdio: ['pipe', 'inherit', 'inherit'], env: process.env });
const q = (s) => `'${String(s).replace(/'/g, "''")}'`;
// Shops priced in francs are shown in dollars: fixed late-December 2026 reference rate, not a live one.
const RWF_PER_USD = 1478;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function call(token, method, path, body, key) {
  const res = await fetch(API + path, {
    method,
    headers: { 'Content-Type': 'application/json', ...(token && { Authorization: `Bearer ${token}` }), ...(key && { 'Idempotency-Key': key }) },
    body: body && JSON.stringify(body),
  });
  const text = await res.text();
  if (res.status === 429) { await sleep(61_000); return call(token, method, path, body, key); } // auth is limited to 20/min per IP
  if (!res.ok) throw new Error(`${method} ${path} -> ${res.status} ${text}`);
  return text ? JSON.parse(text) : null;
}
const login = async (email) => (await call(null, 'POST', '/auth/login', { email, password: PASSWORD })).accessToken;

async function until(what, fn) {
  for (let i = 0; i < 90; i++) { const v = await fn(); if (v) return v; await sleep(1000); }
  throw new Error(`Timed out waiting for ${what}`);
}

const PEOPLE = { organizer: 'Demo Organiser', aline: 'Demo Aline', bob: 'Demo Bob', carol: 'Demo Carol', diane: 'Demo Diane', supplier: 'Demo Supplier' };
const J = 'https://jordanphonestore.rw/product/', G = 'https://gizmocean.com/product/';
const PRODUCTS = [
  ['a17', 'Phones', J + 'samsung-galaxy-a17/'],
  ['iphone16', 'Phones', J + 'iphone-16/'],
  ['s25', 'Phones', J + 'samsung-galaxy-s25-ultra/'],
  ['a25', 'Phones', J + 'samsung-galaxy-a25-5g/'],
  ['iphone15', 'Phones', J + 'iphone-15/'],
  ['macbook', 'Computers', J + 'macbook-air-13-inch-laptop-with-m3-chip/'],
  ['fridge', 'Home appliances', G + 'buy-refrigerator-in-rwanda/'],
  ['blender', 'Home appliances', G + 'sonac-2-in-1-blender/'],
  ['microwave', 'Home appliances', G + 'buy-microwave-oven-in-rwanda/'],
  ['washer', 'Home appliances', G + 'buy%e2%81%a0-wa%e2%81%a0shing-machine-in-rwanda/'],
  ['ssd', 'Computers', G + 'ssd-sata-256gb-buy-electronics-online-rwanda/'],
  ['gamepad', 'Electronics', G + 'ucom-uc-js708s2%e2%81%a0-wired-gamepad-joystick/'],
  // shown in the shop with no group yet
  ['g14', 'Home appliances', G + 'buy-electri%e2%81%a0c-kettle-in-rwan%e2%81%a0da/'],
  ['g15', 'Home appliances', G + 'buy-meat-grinder-in-rwanda/'],
  ['g16', 'Home appliances', G + 'buy-air-cooler-in-rwanda/'],
  ['g17', 'Home appliances', G + 'buy-water-dispenser-in-rwanda/'],
  ['g18', 'Home appliances', G + 'buy-gas-cooker-in-rwanda/'],
  ['g19', 'Home appliances', G + 'buy-steam-iron-in-rwanda/'],
  ['g20', 'Home appliances', G + 'sharp-air-purifier-humidifier-kc850u/'],
  ['g10', 'Computers', G + 'hp-envy-x360-2-in-1-convertible/'],
  ['g11', 'Computers', G + 'lenovo-thinkpad-e11-yoga-gen-6/'],
  ['g12', 'Computers', G + 'c%e2%81%a0anon-pixma-g2420-megatank-pr%e2%81%a0inter-rwanda/'],
  ['g13', 'Computers', G + 'apple-11%e2%81%a0-%e2%81%a0inch-ipad-pro-price-in-rwanda/'],
  ['g0', 'Electronics', G + 'buy-samsung-55-inch-qled-smart-tv-4k-in-rwanda/'],
  ['g1', 'Electronics', G + 'hisense-43a6h-43-inch-smart-tv-price-in-rwanda/'],
  ['g2', 'Electronics', G + 'jbl-tune-720bt/'],
  ['g3', 'Electronics', G + 'anker-soundcore-r50i/'],
  ['g4', 'Electronics', G + 'soundcore-q20i-price-in-rwanda/'],
  ['g5', 'Electronics', G + 'jbl-boombox-3-price-in-rwanda/'],
  ['g6', 'Electronics', G + 'playstation-5-digital-edition-console-rwanda/'],
  ['g7', 'Electronics', G + 'nintendo-switch-with-neon-blue-and-neon-red-joy-con/'],
  ['g8', 'Electronics', G + 'apple-watch-series-10-price-in-rwanda/'],
  ['g9', 'Electronics', G + 'apple-airpods-with-wireless-charging-case/'],
  ['j0', 'Phones', J + 'samsung-galaxy-a15/'],
  ['j1', 'Computers', J + '14%e2%80%91inch-macbook-pro-with-apple-m3-chip/'],
  ['j2', 'Phones', J + 'iphone-16-pro-max/'],
  ['j3', 'Phones', J + 'iphone-16-pro/'],
  ['j4', 'Phones', J + 'iphone-15-pro/'],
  ['j5', 'Phones', J + 'iphone-17-pro/'],
  ['j6', 'Phones', J + 'galaxy-s24-ultra/'],
  ['j7', 'Phones', J + 'samsung-galaxy-s26-ultra/'],
  // beyond electronics: bulk goods from two more shops
  ['b0', 'Groceries & Staples', 'https://murukali.com/products/thailand-rice-25kg'],
  ['b1', 'Groceries & Staples', 'https://murukali.com/products/kabuye-brown-sugar-25kg'],
  ['b2', 'Groceries & Staples', 'https://murukali.com/products/karanga-oil-5l'],
  ['b3', 'Groceries & Staples', 'https://murukali.com/products/azam-home-baking-flour'],
  ['b4', 'Groceries & Staples', 'https://murukali.com/products/linda-powder-milk-2-5kg'],
  ['b5', 'Groceries & Staples', 'https://murukali.com/products/kivu-bourbon-coffee-500g'],
  ['b6', 'Groceries & Staples', 'https://murukali.com/products/nil-water-500ml-24pcs'],
  ['b7', 'Household & Cleaning', 'https://murukali.com/products/supa-toilet-paper-10pcs'],
  ['b8', 'Household & Cleaning', 'https://murukali.com/products/eco-green-liquid-soap-5l-jerrycan'],
  ['b9', 'Household & Cleaning', 'https://murukali.com/products/water-glass-6pcs'],
  ['b10', 'Groceries & Staples', 'https://rwandamart.rw/product/ubufatanye-honey-1kg/'],
  ['b11', 'Groceries & Staples', 'https://rwandamart.rw/product/nutrimilk-composite-flour/'],
  ['b12', 'Furniture', 'https://rwandamart.rw/product/kanjogera-full-sofa-set/'],
  ['b13', 'Furniture', 'https://rwandamart.rw/product/nyiragongo-5-seats-sofa/'],
  ['b14', 'Furniture', 'https://rwandamart.rw/product/inzora-sofa-3-seater/'],
  ['b15', 'Fashion', 'https://rwandamart.rw/product/f-and-y-made-in-rwanda-white-long-sleeve-men-shirt-with-imigongo/'],
  ['b16', 'Fashion', 'https://rwandamart.rw/product/lyra-maxi-dress-white/'],
  ['b17', 'Fashion', 'https://rwandamart.rw/product/iwacu-leather-sandals/'],
  ['b18', 'Fashion', 'https://rwandamart.rw/product/iwacu-kitenge-sandals/'],
  ['b19', 'Sports & Outdoors', 'https://rwandamart.rw/product/ambassadors-football-size-5/'],
  ['b20', 'Sports & Outdoors', 'https://rwandamart.rw/product/adjustable-dumbbell-set/'],
  ['b21', 'Sports & Outdoors', 'https://rwandamart.rw/product/folding-camping-chair/'],
  ['b22', 'Sports & Outdoors', 'https://rwandamart.rw/product/auto-camping-tent-1-3-person/'],
  // international shops, priced in dollars by the shop itself
  ['cola', 'Groceries & Staples', 'https://drinkolipop.com/products/vintage-cola'],
  ['coffee', 'Groceries & Staples', 'https://www.deathwishcoffee.com/products/death-wish-coffee'],
  ['breadboard', 'Electronics', 'https://www.adafruit.com/product/64'],
  ['metro', 'Electronics', 'https://www.adafruit.com/product/50'],
  ['trinket', 'Electronics', 'https://www.adafruit.com/product/2000'],
  ['powerboost', 'Electronics', 'https://www.adafruit.com/product/1944'],
  ['pi', 'Computers', 'https://www.adafruit.com/product/998'],
];

for (const [name, displayName] of Object.entries(PEOPLE)) {
  await call(null, 'POST', '/auth/register', { email: `${name}@demo.bulkmate.local`, password: PASSWORD, displayName, countryCode: 'RW' });
}
sql(`UPDATE users SET email_verified = true WHERE email LIKE '%@demo.bulkmate.local';`);
const [admin, organizer, supplier] = await Promise.all([ADMIN, 'organizer@demo.bulkmate.local', 'supplier@demo.bulkmate.local'].map(login));

// "Electronics" ships with the backend (V6); the others are added here
const categories = Object.fromEntries((await call(null, 'GET', '/categories')).map((c) => [c.name, c.id]));
for (const name of new Set(PRODUCTS.map((p) => p[1]))) categories[name] ??= (await call(admin, 'POST', '/admin/categories', { name })).id;

const ids = {};
for (const [key, category, url] of PRODUCTS) {
  try {
    // shops sometimes time out: try three times before giving up on a product
    const submit = () => call(organizer, 'POST', '/products/submit', { url });
    const pause = (e) => sleep(5000).then(() => { console.warn(`  retrying ${url}: ${String(e.message).slice(0, 80)}`); return submit(); });
    const r = await submit().catch(pause).catch(pause);
    const l = r.selectedListing;
    if (!l.advertisedPrice || !['RWF', 'USD'].includes(l.currency)) throw new Error('no dollar or franc price on the page');
    const price = l.currency === 'USD' ? l.advertisedPrice : Math.round((l.advertisedPrice / RWF_PER_USD) * 100) / 100;
    if (l.currency === 'RWF') sql(`UPDATE product_listings SET advertised_price = ${price}, currency = 'USD' WHERE id = ${q(l.id)};`);
    ids[key] = { p: r.product.id, v: l.variantId, l: l.id, name: r.product.name.replace(/\s+[–|-]\s+(Buy|Rwanda ?mart|Murukali)\b.*$/i, '').slice(0, 150), price };
    sql(`UPDATE products SET category_id = ${q(categories[category])}, name = ${q(ids[key].name)} WHERE id = ${q(r.product.id)};`);
    console.log(`  fetched ${ids[key].name} — $${price}`);
  } catch (e) {
    console.warn(`  skipped ${url}: ${String(e.message).slice(0, 160)}`);
  }
  await sleep(1000); // one gentle request at a time to the stores
}
const need = ['a17', 'iphone16', 'fridge', 'blender'];
if (need.some((k) => !ids[k])) throw new Error('Could not fetch the demo products. Check the internet connection and that the stores are reachable.');

const vendor = await call(supplier, 'POST', '/suppliers/register', { businessName: 'Demo Wholesale (synthetic)', contactEmail: 'supplier@demo.bulkmate.local', countryCode: 'RW' });
await call(admin, 'POST', `/admin/suppliers/${vendor.id}/approve`);
await call(admin, 'PUT', `/admin/suppliers/${vendor.id}/integration-mode`, { mode: 'SIMULATED' });
await call(supplier, 'POST', '/suppliers/me/listings', { variantId: ids.blender.v, supplierSku: 'DEMO-BLENDER', minOrderQuantity: 5, leadTimeDays: 3 });

// Target prices are the demo organiser's aim, NOT an offer from the store; the app says so on the group page.
const off = (price, pct) => Math.round(price * (100 - pct)) / 100;
async function group(key, target, days, extra = {}) {
  const x = ids[key];
  return call(organizer, 'POST', '/groups', {
    title: `${x.name} group buy`, description: 'Demonstration group with synthetic bookings.', variantId: x.v, listingId: x.l, targetQuantity: target,
    unitLabel: 'unit', currency: 'USD', deadline: new Date(Date.now() + days * 86_400_000).toISOString(), fulfillmentType: 'PICKUP',
    pickupLocation: 'Demo pickup point, Kimironko, Kigali', countryCode: 'RW', publish: true,
    tiers: [{ minQuantity: 1, unitPrice: x.price }, { minQuantity: Math.ceil(target / 2), unitPrice: off(x.price, 3) }, { minQuantity: target, unitPrice: off(x.price, 7) }],
    ...extra,
  });
}
const tokens = {};
const join = async (name, g, quantity) => {
  tokens[name] ??= await login(`${name}@demo.bulkmate.local`);
  return call(tokens[name], 'POST', `/groups/${g.id}/commitments`, { quantity }, `seed-${name}-${g.id}`);
};

// Headline group: 8 of 10, so the presenter's 2 phones complete it live.
const phone = await group('a17', 10, 6);
for (const [who, qty] of [['bob', 3], ['carol', 3], ['diane', 2]]) await join(who, phone, qty);
const iphone = await group('iphone16', 8, 9);
await join('bob', iphone, 1); await join('diane', iphone, 2);
const fridge = await group('fridge', 6, 4);
await join('carol', fridge, 2);
// bulk staples filling up too
if (ids.b0) await join('bob', await group('b0', 10, 8), 4);
if (ids.b2) await join('carol', await group('b2', 12, 5), 7);
if (ids.cola) await join('bob', await group('cola', 20, 7), 14);
if (ids.coffee) await join('carol', await group('coffee', 12, 9), 5);
if (ids.breadboard) await join('diane', await group('breadboard', 50, 11), 20);
if (ids.macbook) await join('aline', await group('macbook', 5, 12), 1);

// An already-funded journey: quote -> lock -> SIMULATED payments -> SIMULATED supplier -> allocation -> pickup.
const done = await group('blender', 10, 3, { title: 'Blender buy (ready for pickup)' });
const quote = await call(supplier, 'POST', `/groups/${done.id}/quotes`, { minOrderQuantity: 5, validUntil: new Date(Date.now() + 5 * 86_400_000).toISOString(), leadTimeDays: 3,
  tiers: [{ minQuantity: 1, unitPrice: off(ids.blender.price, 7) }] });
await call(organizer, 'POST', `/groups/${done.id}/quotes/${quote.id}/accept`);
await join('aline', done, 4);
await join('bob', done, 6);
for (const name of ['aline', 'bob']) {
  const intent = await until(`${name}'s payment to be initiated`, async () => (await call(tokens[name], 'GET', '/payments/intents')).items.find((i) => i.groupId === done.id && i.status !== 'CREATED'));
  await until(`${name}'s simulated payment`, () => call(tokens[name], 'POST', `/payments/intents/${intent.id}/simulate`, { outcome: 'SUCCESS' }).catch((e) => { if (String(e).includes('NOT_INITIATED')) return null; throw e; }));
}
const orders = await until('allocation', async () => {
  const page = await call(organizer, 'GET', `/groups/${done.id}/orders`);
  return page.items.length === 2 && page.items.every((o) => o.status === 'ALLOCATED') && page.items;
});
for (const o of orders) await call(admin, 'POST', `/orders/${o.id}/ready-for-pickup`);

console.log(`\nDemo data ready (real store products, synthetic people and bookings).  Password for every account: ${PASSWORD}
  aline@demo.bulkmate.local      presenter: has a ready-for-pickup order, not yet in the Galaxy A17 group
  organizer@demo.bulkmate.local  organiser tools
  admin@demo.bulkmate.local      operations view\n`);
