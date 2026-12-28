import { useCallback, useEffect, useRef, useState, useSyncExternalStore, type AnchorHTMLAttributes, type ReactNode } from 'react';
import { ApiError, getUser, subscribe } from './api/client';
import type { Group } from './api/types';
import { compare } from './compare';
import type { Card } from './data';
import { money, storeName, type Tone } from './format';

export const useUser = () => useSyncExternalStore(subscribe, getUser);

export function navigate(to: string) {
  history.pushState(null, '', to);
  dispatchEvent(new PopStateEvent('popstate'));
  scrollTo(0, 0);
}

export function Link({ to, children, ...rest }: { to: string } & AnchorHTMLAttributes<HTMLAnchorElement>) {
  return (
    <a href={to} {...rest} onClick={(e) => {
      if (e.metaKey || e.ctrlKey || e.shiftKey) return;
      e.preventDefault();
      navigate(to);
    }}>{children}</a>
  );
}

/** Load data for a page. `reload` refetches without blanking what is shown. */
export function useLoad<T>(load: () => Promise<T>, deps: unknown[]) {
  const [state, setState] = useState<{ data?: T; error?: ApiError | Error; loading: boolean }>({ loading: true });
  const seq = useRef(0);
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const run = useCallback(() => {
    const n = ++seq.current;
    return load().then(
      (data) => { if (n === seq.current) setState({ data, loading: false }); },
      (error) => { if (n === seq.current) setState((s) => ({ data: s.data, error, loading: false })); },
    );
  }, deps);
  useEffect(() => { setState({ loading: true }); void run(); }, [run]);
  return { ...state, reload: run };
}

export function Loading() {
  return <div className="state" role="status"><span className="spinner" aria-hidden /> Loading…</div>;
}
export function ErrorBox({ error, retry }: { error: Error; retry?: () => void }) {
  return (
    <div className="alert bad" role="alert">
      <span>{error.message}</span>
      {retry && <button className="btn small ghost" onClick={retry}>Try again</button>}
    </div>
  );
}
export function Empty({ title, children }: { title: string; children?: ReactNode }) {
  return <div className="state empty"><strong>{title}</strong>{children}</div>;
}
export const Badge = ({ label: [text, tone] }: { label: [string, Tone] }) => <span className={`badge ${tone}`}>{text}</span>;

/** Loading / error / data switch used by every page. */
export function Loaded<T>({ q, children }: { q: ReturnType<typeof useLoad<T>>; children: (data: T) => ReactNode }) {
  if (q.data !== undefined) return <>{q.error && <ErrorBox error={q.error} retry={q.reload} />}{children(q.data)}</>;
  if (q.error) return <ErrorBox error={q.error} retry={q.reload} />;
  return <Loading />;
}

/** Runs a write once at a time and surfaces its error. */
export function useAction() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<Error | null>(null);
  const run = async (fn: () => Promise<unknown>) => {
    setBusy(true);
    setError(null);
    try { await fn(); return true; }
    catch (e) { setError(e as Error); return false; }
    finally { setBusy(false); }
  };
  return { busy, error, run };
}

export function ProductImage({ src, alt }: { src?: string; alt: string }) {
  const [broken, setBroken] = useState(false);
  if (!src || broken) return <div className="img placeholder" role="img" aria-label={`${alt} (no image)`}>{alt.charAt(0)}</div>;
  // some shops publish photo links with a doubled slash that their own CDN answers with 404
  return <img className="img" src={src.replace(/^(https?:\/\/[^/]+)\/{2,}/, '$1/')} alt={alt} loading="lazy" referrerPolicy="no-referrer" onError={() => setBroken(true)} />;
}

export const left = (g: Group) => Math.max(0, g.targetQuantity - g.committedQuantity);

export function ProductCard({ product, listing, group }: Card) {
  const price = group ? group.currentUnitPrice : listing?.advertisedPrice;
  const currency = group?.currency ?? listing?.currency;
  return (
    <Link to={group ? `/groups/${group.id}` : `/products/${product.id}`} className="card product">
      <div className="shot">
        <ProductImage src={product.images[0]} alt={product.name} />
        {listing && <span className="store">{storeName(listing.storeHost)}</span>}
      </div>
      <div className="pad stack">
        <h3 className="clamp">{product.name}</h3>
        {group ? <Prices g={group} /> : price != null && currency && (
          <div className="prices"><span className="price">{money(price, currency)}</span><span className="small muted">alone · no group yet</span></div>
        )}
        {group && <Meter g={group} />}
        <span className={`btn small ${group ? '' : 'ghost'}`}>{group ? 'Book yours' : 'Start a group'}</span>
      </div>
    </Link>
  );
}

function Prices({ g }: { g: Group }) {
  const c = compare(g, 1);
  return (
    <div className="prices">
      {c.alone != null && c.alone > c.best && <span className="small muted">Alone <s>{money(c.alone, g.currency)}</s></span>}
      <span className="price">{money(c.best, g.currency)}</span>
      <span className="small muted">{c.locked ? 'locked for the group' : c.best < c.now ? `together, at ${c.at} booked` : 'together'}</span>
    </div>
  );
}

export function Meter({ g }: { g: Group }) {
  const pct = Math.min(100, g.progressPercent);
  return (
    <div>
      <div className="bar" role="progressbar" aria-valuenow={pct} aria-valuemin={0} aria-valuemax={100} aria-label="Booked so far">
        <span style={{ width: `${pct}%` }} />
      </div>
      <div className="row between small">
        <span><b>{g.committedQuantity}</b> of {g.targetQuantity} booked</span>
        <span className="hot">{left(g) === 0 ? 'Target reached' : `${left(g)} left`}</span>
      </div>
    </div>
  );
}

export function Field({ label, hint, children }: { label: string; hint?: string; children: ReactNode }) {
  return <label className="field"><span>{label}</span>{children}{hint && <small className="muted">{hint}</small>}</label>;
}

/** Quantity input with big minus/plus targets; typing still works. 0 means the box is empty. */
export function Stepper({ value, onChange, max, name, label }: { value: number; onChange: (n: number) => void; max?: number; name?: string; label: string }) {
  return (
    <span className="stepper">
      <button type="button" aria-label="Less" disabled={value <= 1} onClick={() => onChange(value - 1)}>−</button>
      <input type="number" inputMode="numeric" name={name} aria-label={label} min={1} max={max} step={1} required value={value || ''} onChange={(e) => onChange(Number(e.target.value))} />
      <button type="button" aria-label="More" disabled={max != null && value >= max} onClick={() => onChange(value + 1)}>+</button>
    </span>
  );
}

/** Text tabs with an underline that slides to the chosen one. */
export function Tabs({ items, value, onChange }: { items: [string, string][]; value: string; onChange: (v: string) => void }) {
  const bar = useRef<HTMLDivElement>(null);
  const line = useRef<HTMLSpanElement>(null);
  useEffect(() => {
    const move = () => {
      const on = bar.current?.querySelector<HTMLElement>('[aria-pressed=true]');
      if (on && line.current) Object.assign(line.current.style, { width: `${on.offsetWidth}px`, transform: `translate(${on.offsetLeft}px, ${on.offsetTop + on.offsetHeight}px)` });
    };
    move();
    addEventListener('resize', move);
    void document.fonts?.ready.then(move);
    return () => removeEventListener('resize', move);
  });
  return (
    <div className="tabs" ref={bar}>
      {items.map(([v, label]) => <button key={v} type="button" aria-pressed={value === v} onClick={() => onChange(v)}>{label}</button>)}
      <span className="underline" ref={line} aria-hidden />
    </div>
  );
}
