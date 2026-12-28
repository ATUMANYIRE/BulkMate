export const money = (amount: number, currency: string) =>
  new Intl.NumberFormat('en-RW', { style: 'currency', currency, currencyDisplay: currency === 'USD' ? 'narrowSymbol' : 'symbol', maximumFractionDigits: currency === 'RWF' ? 0 : 2 }).format(amount);

/** Unit labels are free text typed by the organiser ("bag"); short ones (kg, L) are left alone. */
export const units = (n: number, label: string) => `${n} ${n === 1 || label.length <= 2 || label.endsWith('s') ? label : label + 's'}`;

export const date = (iso: string) => new Date(iso).toLocaleDateString('en-GB', { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'Africa/Kigali' });
export const dateTime = (iso: string) => new Date(iso).toLocaleString('en-GB', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', timeZone: 'Africa/Kigali' });

export function timeLeft(deadline: string, now = Date.now()) {
  const s = Math.floor((new Date(deadline).getTime() - now) / 1000);
  if (s <= 0) return 'Closed';
  const d = Math.floor(s / 86400), h = Math.floor((s % 86400) / 3600);
  if (d > 0) return `${d}d ${h}h left`;
  return h > 0 ? `${h}h ${Math.floor((s % 3600) / 60)}m left` : `${Math.max(1, Math.floor(s / 60))}m left`;
}

export type Tone = 'good' | 'wait' | 'bad' | 'muted';
type Label = [string, Tone];
const humanize = (s: string): Label => [s.charAt(0) + s.slice(1).toLowerCase().replace(/_/g, ' '), 'muted'];

const GROUP: Record<string, Label> = {
  DRAFT: ['Draft', 'muted'], OPEN: ['Open', 'good'], TARGET_REACHED: ['Target reached', 'good'], LOCKED: ['Locked', 'wait'],
  PAYMENT_PENDING: ['Awaiting payments', 'wait'], FUNDED: ['Funded', 'good'], PURCHASING: ['Purchasing', 'wait'], PURCHASED: ['Purchased', 'good'],
  DISTRIBUTING: ['Distributing', 'wait'], COMPLETED: ['Completed', 'good'], FAILED: ['Did not go ahead', 'bad'], CANCELLED: ['Cancelled', 'bad'],
};
const COMMITMENT: Record<string, Label> = {
  ACTIVE: ['Booked · nothing charged', 'good'], LOCKED: ['Price locked · nothing charged', 'wait'], PAYMENT_PENDING: ['Payment pending · not charged', 'wait'],
  PAID: ['Paid', 'good'], CANCELLED: ['Booking cancelled', 'muted'], REFUNDED: ['Refunded', 'muted'], FULFILLED: ['Fulfilled', 'good'],
};
const ORDER: Record<string, Label> = {
  AWAITING_PURCHASE: ['Waiting for purchase', 'wait'], ALLOCATED: ['Allocated', 'good'], SHIPPED: ['Shipped', 'wait'], READY_FOR_PICKUP: ['Ready for pickup', 'good'],
  DELIVERED: ['Delivered', 'good'], EXCEPTION: ['Needs attention', 'bad'], CANCELLED: ['Cancelled', 'muted'], REFUNDED: ['Refunded', 'muted'],
};

export const groupStatus = (s: string) => GROUP[s] ?? humanize(s);
export const orderStatus = (s: string) => ORDER[s] ?? humanize(s);
/** A "paid" status backed by the simulated provider must never read as real money. */
export const commitmentStatus = (s: string, simulated?: boolean): Label => {
  const l = COMMITMENT[s] ?? humanize(s);
  return simulated && (s === 'PAID' || s === 'FULFILLED' || s === 'REFUNDED') ? [`${l[0]} (simulated, no money moved)`, l[1]] : l;
};

/** Why a group can't be joined, or null when it can. */
export const acceptsCommitments = (status: string, deadline: string, now = Date.now()) =>
  (status === 'OPEN' || status === 'TARGET_REACHED') && new Date(deadline).getTime() > now;

const STORES: Record<string, string> = { 'jordanphonestore.rw': 'Jordan Phone Store', 'gizmocean.com': 'Gizmocean', 'rwandamart.rw': 'RwandaMart', 'murukali.com': 'Murukali',
  'drinkolipop.com': 'Olipop', 'deathwishcoffee.com': 'Death Wish Coffee', 'adafruit.com': 'Adafruit' };
export const storeName = (host: string) => STORES[host.replace(/^www\./, '')] ?? host.replace(/^www\./, '');
/** Store pages are third-party data: only ever link out over http(s). */
export const externalUrl = (url: string) => (/^https?:\/\//i.test(url) ? url : undefined);
