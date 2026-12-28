import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, api, getUser, refresh, setSession } from './api/client';
import type { TokenResponse } from './api/types';
import { acceptsCommitments, commitmentStatus, externalUrl, money, storeName, timeLeft, units } from './format';
import { safeNext } from './pages/Auth';
import { compare } from './compare';

const store = new Map<string, string>();
vi.stubGlobal('sessionStorage', { getItem: (k: string) => store.get(k) ?? null, setItem: (k: string, v: string) => store.set(k, v), removeItem: (k: string) => store.delete(k) });
const fetchMock = vi.fn();
vi.stubGlobal('fetch', fetchMock);

const reply = (status: number, body: unknown = {}) => new Response(JSON.stringify(body), { status });
const session = (n: number) => ({ accessToken: `a${n}`, refreshToken: `r${n}`, expiresIn: 900, user: { id: 'u' } }) as TokenResponse;
const calls = (path: string) => fetchMock.mock.calls.filter(([url]) => url === `/api/v1${path}`);

beforeEach(() => { fetchMock.mockReset(); setSession(null); });

describe('api client', () => {
  it('refreshes once for concurrent 401s and replays with the new token', async () => {
    setSession(session(1));
    fetchMock.mockImplementation(async (url: string, init: RequestInit) =>
      url.endsWith('/auth/refresh') ? reply(200, session(2)) : (init.headers as Record<string, string>).Authorization === 'Bearer a2' ? reply(200, { ok: true }) : reply(401));
    await expect(Promise.all([api('/orders'), api('/commitments')])).resolves.toHaveLength(2);
    expect(calls('/auth/refresh')).toHaveLength(1);
    expect(store.get('bulkmate.refresh')).toBe('r2');
  });

  it('keeps the session when refresh is rate limited, drops it when the token is rejected', async () => {
    setSession(session(1));
    fetchMock.mockResolvedValue(reply(429));
    await expect(refresh()).resolves.toBe(false);
    expect(getUser()).not.toBeNull();
    fetchMock.mockResolvedValue(reply(401));
    await expect(refresh()).resolves.toBe(false);
    expect(getUser()).toBeNull();
    expect(store.size).toBe(0);
  });

  it('retries a failed read once but never replays a write', async () => {
    fetchMock.mockResolvedValueOnce(reply(503)).mockResolvedValue(reply(200, { ok: 1 }));
    await expect(api('/groups')).resolves.toEqual({ ok: 1 });
    fetchMock.mockReset().mockResolvedValue(reply(503));
    await expect(api('/groups', { method: 'POST', body: {} })).rejects.toBeInstanceOf(ApiError);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('surfaces field violations and the idempotency key', async () => {
    fetchMock.mockResolvedValue(reply(400, { code: 'VALIDATION', violations: [{ field: 'quantity', message: 'must be at least 1' }] }));
    await expect(api('/x', { method: 'POST', body: {}, idempotencyKey: 'k1' })).rejects.toMatchObject({ code: 'VALIDATION', message: 'quantity: must be at least 1' });
    expect(fetchMock.mock.calls[0][1].headers['Idempotency-Key']).toBe('k1');
  });
});

describe('labels and formatting', () => {
  it('never presents a pending or simulated payment as real money', () => {
    expect(commitmentStatus('PAYMENT_PENDING')[0]).toMatch(/not charged/);
    expect(commitmentStatus('PAID', true)[0]).toMatch(/simulated, no money moved/);
    expect(commitmentStatus('ACTIVE')[0]).toMatch(/nothing charged/);
    expect(commitmentStatus('SOMETHING_NEW')[0]).toBe('Something new');
  });

  it('closes joining by status and deadline', () => {
    const later = new Date(Date.now() + 60_000).toISOString();
    expect(acceptsCommitments('TARGET_REACHED', later)).toBe(true);
    expect(acceptsCommitments('PAYMENT_PENDING', later)).toBe(false);
    expect(acceptsCommitments('OPEN', new Date(Date.now() - 1).toISOString())).toBe(false);
  });

  it('formats money, time and units', () => {
    expect(money(29500.4, 'RWF')).toMatch(/29,500$/);
    expect(timeLeft('2030-01-03T02:00:00Z', Date.parse('2030-01-01T00:00:00Z'))).toBe('2d 2h left');
    expect([units(1, 'bag'), units(2, 'bag'), units(5, 'kg')]).toEqual(['1 bag', '2 bags', '5 kg']);
  });

  it('names stores and only links out over http(s)', () => {
    expect(storeName('www.gizmocean.com')).toBe('Gizmocean');
    expect(externalUrl('https://shop.example/p')).toBe('https://shop.example/p');
    expect(externalUrl('javascript:alert(1)')).toBeUndefined();
  });

  it('only redirects to same-site paths after sign in', () => {
    expect(safeNext('/groups/1')).toBe('/groups/1');
    for (const bad of ['https://evil.example', '//evil.example', '/\\evil.example', '']) expect(safeNext(bad)).toBe('/dashboard');
  });
});

describe('alone vs together', () => {
  const tier = (minQuantity: number, unitPrice: number) => ({ minQuantity, unitPrice, current: false });
  const g = { retailUnitPrice: 100, currentUnitPrice: 97, finalUnitPrice: null, targetQuantity: 10, tiers: [tier(1, 100), tier(5, 97), tier(10, 90)] };
  it('compares the store price with the lowest tier, and with the fixed price once locked', () => {
    expect(compare(g, 2)).toMatchObject({ alone: 100, now: 97, best: 90, at: 10, save: 20 });
    expect(compare({ ...g, finalUnitPrice: 97 }, 2)).toMatchObject({ best: 97, locked: true, save: 6 });
  });
  it('claims no saving without one', () => {
    expect(compare({ ...g, currentUnitPrice: 100, tiers: [tier(1, 100)] }, 3).save).toBe(0);
    expect(compare({ ...g, retailUnitPrice: null }, 1).save).toBe(0);
  });
});
