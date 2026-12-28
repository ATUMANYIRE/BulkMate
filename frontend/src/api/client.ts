import type { TokenResponse, User } from './types';

const BASE = (import.meta.env.VITE_API_BASE_URL ?? '') + '/api/v1';
const KEY = 'bulkmate.refresh';

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string, public fields: Record<string, string> = {}) {
    super(message);
  }
}

// The API is bearer-token only (no cookies). Access token stays in memory; the rotating refresh token is kept per tab.
let access: string | null = null;
let user: User | null = null;
let refreshing: Promise<boolean> | null = null;
const listeners = new Set<() => void>();

export const getUser = () => user;
export const subscribe = (fn: () => void) => { listeners.add(fn); return () => void listeners.delete(fn); };

export function setSession(t: TokenResponse | null) {
  access = t?.accessToken ?? null;
  user = t?.user ?? null;
  if (t) sessionStorage.setItem(KEY, t.refreshToken);
  else sessionStorage.removeItem(KEY);
  listeners.forEach((l) => l());
}

export function setUser(u: User) {
  user = u;
  listeners.forEach((l) => l());
}

/** Single flight: the backend revokes the whole session if a rotated refresh token is presented twice. */
export function refresh(): Promise<boolean> {
  refreshing ??= (async () => {
    const token = sessionStorage.getItem(KEY);
    if (!token) return false;
    try {
      setSession(await send<TokenResponse>('POST', '/auth/refresh', { refreshToken: token }));
      return true;
    } catch (e) {
      // only a rejected token ends the session: a 429 (auth is rate-limited per IP) or outage must keep it for the next try
      if (e instanceof ApiError && [400, 401, 403].includes(e.status)) setSession(null);
      return false;
    }
  })().finally(() => { refreshing = null; });
  return refreshing;
}

export async function logout() {
  const token = sessionStorage.getItem(KEY);
  setSession(null);
  if (token) await send('POST', '/auth/logout', { refreshToken: token }).catch(() => {});
}

// endpoints that take no access token (and where a 401 must not trigger a refresh)
const PUBLIC = /^\/auth\/(login|register|refresh|logout$|verify-email$|password\/(forgot|reset))/;

async function send<T>(method: string, path: string, body?: unknown, idempotencyKey?: string): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  // an expired bearer token on a public endpoint would be rejected with 401
  if (access && !PUBLIC.test(path)) headers.Authorization = `Bearer ${access}`;
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey;

  let res: Response;
  try {
    res = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  } catch {
    throw new ApiError(0, 'NETWORK', 'Cannot reach BulkMate. Check your connection and try again.');
  }
  const text = await res.text();
  let data: any = null;
  try { data = text ? JSON.parse(text) : null; } catch { /* non-JSON error page from a proxy */ }
  if (!res.ok) {
    const fields = Object.fromEntries((data?.violations ?? []).map((v: { field: string; message: string }) => [v.field, v.message]));
    const message = Object.entries(fields).map(([f, m]) => `${f}: ${m}`).join('; ')
      || data?.message
      || (res.status >= 500 ? 'The server is unavailable right now. Please try again.' : `Request failed (${res.status})`);
    throw new ApiError(res.status, data?.code ?? 'ERROR', message, fields);
  }
  return data as T;
}

export async function api<T>(path: string, opts: { method?: string; body?: unknown; idempotencyKey?: string } = {}): Promise<T> {
  const method = opts.method ?? 'GET';
  const go = () => send<T>(method, path, opts.body, opts.idempotencyKey);
  try {
    return await go();
  } catch (e) {
    if (!(e instanceof ApiError)) throw e;
    // 401 means the request was not processed, so replaying it once is safe for any method
    if (e.status === 401 && !PUBLIC.test(path) && (await refresh())) return go();
    // only reads are retried on outages: a write may already have been applied
    if (method === 'GET' && [0, 502, 503, 504].includes(e.status)) {
      await new Promise((r) => setTimeout(r, 600));
      return go();
    }
    throw e;
  }
}

/** Reused across retries of the same user action so the backend applies it once. (randomUUID needs https/localhost.) */
export const newKey = () => globalThis.crypto?.randomUUID?.() ?? `k-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
