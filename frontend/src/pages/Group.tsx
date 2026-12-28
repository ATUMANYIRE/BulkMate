import { useEffect, useRef, useState, type FormEvent } from 'react';
import { ApiError, api, newKey } from '../api/client';
import type { Address, Commitment, Group, Listing, Page, Participant, PaymentIntent, Product } from '../api/types';
import Compare from '../Versus';
import { listingOf } from '../data';
import { acceptsCommitments, commitmentStatus, dateTime, externalUrl, groupStatus, money, storeName, timeLeft, units } from '../format';
import { AddressForm } from './Dashboard';
import { Badge, ErrorBox, Link, Loaded, ProductImage, Stepper, left, navigate, useAction, useLoad, useUser } from '../ui';

/** One page for a product and its group buy: the store offer on the left, booking and progress on the right. */
export default function ProductPage({ productId, groupId }: { productId?: string; groupId?: string }) {
  const user = useUser();
  const q = useLoad(async () => {
    const chosen = groupId ? await api<Group>(`/groups/${groupId}`) : null;
    const id = chosen?.productId ?? productId!;
    const [product, listing, open] = await Promise.all([
      api<Product>(`/products/${id}`),
      listingOf(id),
      chosen ? null : api<Page<Group>>(`/groups?productId=${id}&status=OPEN&status=TARGET_REACHED&size=20`),
    ]);
    // once a group locks it leaves the open list, but the people in it must still find it from the product
    const own = !chosen && user && open!.items.length === 0 ? (await api<Page<Group>>(`/groups?productId=${id}&mine=true&size=20&sort=createdAt,desc`)).items.find((x) => !['CANCELLED', 'FAILED', 'COMPLETED'].includes(x.status)) : undefined;
    const g = chosen ?? own ?? [...open!.items].sort((a, b) => b.progressPercent - a.progressPercent)[0] ?? null;
    const [commitments, intents] = g && user
      ? await Promise.all([api<Page<Commitment>>('/commitments?size=100'), api<Page<PaymentIntent>>('/payments/intents?size=100')])
      : [null, null];
    const mine = commitments?.items.find((c) => c.groupId === g!.id && c.status !== 'CANCELLED') ?? null;
    return { product, listing, g, others: (open?.items ?? []).filter((x) => x.id !== g?.id), mine, intent: intents?.items.find((i) => i.commitmentId === mine?.id) ?? null };
  }, [productId, groupId, user?.id]);

  // live progress: poll while the group can still change
  const status = q.data?.g?.status;
  useEffect(() => {
    if (!status || ['COMPLETED', 'FAILED', 'CANCELLED'].includes(status)) return;
    const t = setInterval(() => { if (!document.hidden) void q.reload(); }, 8_000);
    return () => clearInterval(t);
  }, [status, q.reload]);

  return (
    <div className="wrap section">
      <Link to="/products" className="small">← Shop</Link>
      <Loaded q={q}>{({ product, listing, g, others, mine, intent }) => (
        <div className="detail">
          <div className="stack side">
            <div className="card photo"><ProductImage src={product.images[0]} alt={product.name} /></div>
            <Offer product={product} listing={listing} />
          </div>
          <div className="stack">
            <h1>{product.name}</h1>
            {g ? <Deal g={g} listing={listing} mine={mine} intent={intent} changed={q.reload} />
              : <StartGroup product={product} listing={listing} />}
            {others.map((x) => <Link key={x.id} to={`/groups/${x.id}`} className="card pad small">Another group: {x.title} · {left(x)} left</Link>)}
          </div>
        </div>
      )}</Loaded>
    </div>
  );
}

function Offer({ product, listing }: { product: Product; listing?: Listing }) {
  return (
    <div className="card pad stack">
      {listing && <p><span className="store static">{storeName(listing.storeHost)}</span>{listing.advertisedPrice != null && listing.currency && <> listed it at <b>{money(listing.advertisedPrice, listing.currency)}</b></>}</p>}
      {product.description && <p className="small muted clamp4">{product.description}</p>}
      {listing && externalUrl(listing.canonicalUrl) && <a className="small" href={externalUrl(listing.canonicalUrl)} target="_blank" rel="noopener noreferrer">View on {storeName(listing.storeHost)} ↗</a>}
    </div>
  );
}

function Deal({ g, listing, mine, intent, changed }: { g: Group; listing?: Listing; mine: Commitment | null; intent: PaymentIntent | null; changed: () => Promise<void> }) {
  const user = useUser();
  const open = acceptsCommitments(g.status, g.deadline);
  const manager = !!user && (user.id === g.organizer.id || user.roles.some((r) => r === 'ADMIN' || r === 'SUPER_ADMIN'));
  const pct = Math.min(100, g.progressPercent);
  const targets = !g.acceptedQuoteId && g.retailUnitPrice != null && g.tiers.some((t) => t.unitPrice < g.retailUnitPrice!);
  return (
    <>
      <div className="row wrap-row"><Badge label={groupStatus(g.status)} />{open && <span className="small muted">{timeLeft(g.deadline)} · closes {dateTime(g.deadline)}</span>}</div>
      <Compare g={g} store={listing ? storeName(listing.storeHost) : 'The store'} qty={mine?.quantity} />

      <div className="card pad remaining">
        <div className="row between wrap-row">
          <strong className="count">{left(g) === 0 ? 'Target reached' : `${left(g)} left`}</strong>
          <span>{g.committedQuantity} of {g.targetQuantity} booked · {g.participantCount} {g.participantCount === 1 ? 'person' : 'people'}</span>
        </div>
        <div className="bar" role="progressbar" aria-valuenow={pct} aria-valuemin={0} aria-valuemax={100} aria-label="Booked so far"><span style={{ width: `${pct}%` }} /></div>
        {g.nextTier && open && <p className="small">{g.nextTier.unitsToUnlock} more unlocks <b>{money(g.nextTier.unitPrice, g.currency)}</b> each.</p>}
      </div>

      {g.failureReason && <p className="alert bad">This group did not go ahead ({g.failureReason.toLowerCase().replace(/_/g, ' ')}).</p>}
      {mine ? <Mine g={g} c={mine} intent={intent} open={open} changed={changed} />
        : open ? <Join g={g} changed={changed} />
        : <p className="alert">This group is no longer taking bookings.</p>}
      {open && <Share g={g} />}
      <Tiers g={g} />
      {targets && <p className="alert wait small">Lower prices are the organiser’s targets, not an offer from {listing ? storeName(listing.storeHost) : 'the store'}.</p>}
      <dl className="facts">
        <dt>Organiser</dt><dd>{g.organizer.displayName}</dd>
        <dt>{g.fulfillmentType === 'PICKUP' ? 'Pickup' : 'Delivery'}</dt><dd>{g.pickupLocation ?? g.deliveryRegion ?? 'To your address'}</dd>
        <dt>Locks</dt><dd>{g.lockPolicy === 'ON_TARGET' ? 'As soon as the target is met' : 'At the deadline'}</dd>
        {g.sharedCostTotal > 0 && <><dt>Shared costs</dt><dd>{money(g.sharedCostTotal, g.currency)} split across the group</dd></>}
        {g.maxQuantityPerUser != null && <><dt>Limit</dt><dd>{g.maxQuantityPerUser} per person</dd></>}
      </dl>
      {manager && <Manage g={g} changed={changed} />}
    </>
  );
}

function Share({ g }: { g: Group }) {
  const [copied, setCopied] = useState(false);
  const url = `${location.origin}/groups/${g.id}`;
  const text = `Book with me on BulkMate: ${g.productName}. ${left(g)} left.`;
  const copy = () => navigator.clipboard?.writeText(url).then(() => setCopied(true), () => setCopied(false));
  return (
    <div className="card pad stack share">
      <h2>Invite friends</h2>
      <input readOnly aria-label="Group link" value={url} onFocus={(e) => e.target.select()} />
      <div className="row wrap-row">
        <a className="btn small whatsapp" href={`https://wa.me/?text=${encodeURIComponent(`${text} ${url}`)}`} target="_blank" rel="noopener noreferrer">WhatsApp</a>
        {!!navigator.clipboard && <button type="button" className="btn small ghost" onClick={copy}>{copied ? 'Copied ✓' : 'Copy link'}</button>}
        {!!navigator.share && <button type="button" className="btn small ghost" onClick={() => void navigator.share({ title: g.title, text, url }).catch(() => {})}>More…</button>}
      </div>
      {['localhost', '127.0.0.1'].includes(location.hostname) && <p className="small muted">This link only opens on this computer. To share over Wi-Fi, start the demo with SHARE=1.</p>}
    </div>
  );
}

/** For a product nobody has grouped yet: create the group and place the first booking in one step. */
function StartGroup({ product, listing }: { product: Product; listing?: Listing }) {
  const user = useUser();
  const { busy, error, run } = useAction();
  const [mineQty, setMineQty] = useState(1);
  const price = listing?.advertisedPrice, currency = listing?.currency;
  if (price == null || !currency) return <p className="alert">The store page did not give a price, so a group cannot be started for this product.</p>;
  const here = `/products/${product.id}`;
  return (
    <>
      <span className="price big">{money(price, currency)}</span>
      {!user ? (
        <div className="card pad stack"><p>Nobody has started a group for this yet.</p><Link className="btn" to={`/login?next=${here}`}>Sign in to start one</Link></div>
      ) : (
        <form className="card pad stack" onSubmit={(e: FormEvent<HTMLFormElement>) => {
          e.preventDefault();
          const f = Object.fromEntries(new FormData(e.currentTarget)) as Record<string, string>;
          const qty = Number(f.qty), target = Number(f.target);
          void run(async () => {
            const g = await api<Group>('/groups', { method: 'POST', body: {
              title: `${product.name.slice(0, 180)} group buy`, variantId: listing!.variantId, listingId: listing!.id, targetQuantity: target, currency, unitLabel: 'unit',
              deadline: new Date(Date.now() + 14 * 86_400_000).toISOString(), fulfillmentType: 'PICKUP', pickupLocation: f.pickup, countryCode: 'RW', publish: true,
              tiers: [{ minQuantity: 1, unitPrice: price }, ...(f.aim ? [{ minQuantity: target, unitPrice: Number(f.aim) }] : [])],
            } });
            // if this booking fails the group still exists: its page offers the booking again
            await api(`/groups/${g.id}/commitments`, { method: 'POST', body: { quantity: qty }, idempotencyKey: newKey() }).catch(() => {});
            navigate(`/groups/${g.id}`);
          });
        }}>
          <h2>Start a group and book</h2>
          <div className="two">
            <div className="field"><span aria-hidden>How many do you want?</span><Stepper name="qty" label="How many do you want?" value={mineQty} onChange={setMineQty} /></div>
            <label className="field"><span>Group target</span><input name="target" type="number" min={2} required defaultValue={10} /></label>
          </div>
          <label className="field"><span>Price you hope to get at target (optional, {currency})</span><input name="aim" type="number" min={1} max={price} step="any" /></label>
          <label className="field"><span>Pickup point</span><input name="pickup" required maxLength={200} defaultValue="Kigali" /></label>
          {error && <ErrorBox error={error} />}
          <button className="btn accent" disabled={busy}>{busy ? 'Starting…' : 'Start group and book'}</button>
        </form>
      )}
    </>
  );
}

function Tiers({ g }: { g: Group }) {
  const tiers = [...g.tiers].sort((a, b) => a.minQuantity - b.minQuantity);
  return (
    <div className="card pad">
      <h2>Price tiers</h2>
      <table>
        <thead><tr><th>Group total</th><th>Price per {g.unitLabel}</th></tr></thead>
        <tbody>{tiers.map((t) => (
          <tr key={t.minQuantity} className={t.current ? 'current' : ''}>
            <td>{t.minQuantity}+</td><td>{money(t.unitPrice, g.currency)}{t.current && <span className="badge good">Current</span>}</td>
          </tr>
        ))}</tbody>
      </table>
      <p className="small muted">Target: {units(g.targetQuantity, g.unitLabel)}.</p>
    </div>
  );
}

function Join({ g, changed }: { g: Group; changed: () => Promise<void> }) {
  const user = useUser();
  const [qty, setQty] = useState(1);
  const [confirming, setConfirming] = useState(false);
  const [needAddress, setNeedAddress] = useState(false);
  const { busy, error, run } = useAction();
  // one key per distinct request, so a double tap or retry cannot commit twice
  const key = useRef({ qty: 0, value: '' });

  if (!user) return <div className="card pad stack"><p><b>Want it too?</b> Sign in to book yours.</p><div className="row wrap-row"><Link className="btn" to={`/login?next=/groups/${g.id}`}>Sign in to book</Link><Link className="btn ghost" to={`/register?next=/groups/${g.id}`}>Create account</Link></div></div>;

  const estimate = qty * g.currentUnitPrice;
  const submit = () => run(async () => {
    if (key.current.qty !== qty) key.current = { qty, value: newKey() };
    try {
      await api<Commitment>(`/groups/${g.id}/commitments`, { method: 'POST', body: { quantity: qty }, idempotencyKey: key.current.value });
    } catch (e) {
      if (e instanceof ApiError && e.code === 'ADDRESS_REQUIRED') setNeedAddress(true);
      if (e instanceof ApiError && e.status > 0) key.current = { qty: 0, value: '' };
      throw e;
    }
    await changed();
  });

  return (
    <form className="card pad stack" onSubmit={(e: FormEvent) => { e.preventDefault(); if (confirming) void submit(); else setConfirming(true); }}>
      <h2>Book yours</h2>
      <div className="field"><span aria-hidden>How many?</span>
        <Stepper label="How many?" value={qty} max={g.maxQuantityPerUser ?? undefined} onChange={(n) => { setQty(n); setConfirming(false); }} />
      </div>
      <p>Estimated total for your items: <b>{money(estimate || 0, g.currency)}</b><br /><span className="small muted">Plus your share of shared costs and any platform fee. The final price is fixed when the group locks.</span></p>
      {confirming && <p className="alert wait" role="status">You are booking <b>{units(qty, g.unitLabel)}</b>. <b>No money is taken now.</b> Payment is requested only after the group locks; you can cancel before then.</p>}
      {error && <ErrorBox error={error} />}
      {needAddress && <AddressForm saved={(_: Address) => { setNeedAddress(false); void submit(); }} />}
      <div className="row wrap-row">
        <button className="btn accent" disabled={busy}>{busy ? 'Saving…' : confirming ? 'Confirm booking' : 'Book now'}</button>
        {confirming && <button type="button" className="btn ghost" onClick={() => setConfirming(false)}>Back</button>}
      </div>
    </form>
  );
}

function Mine({ g, c, intent, open, changed }: { g: Group; c: Commitment; intent: PaymentIntent | null; open: boolean; changed: () => Promise<void> }) {
  const [qty, setQty] = useState(c.quantity);
  const [leaving, setLeaving] = useState(false);
  const { busy, error, run } = useAction();
  const editable = open && c.status === 'ACTIVE';
  return (
    <div className="card pad stack">
      <div className="row between wrap-row"><h2>Your booking</h2><Badge label={commitmentStatus(c.status, intent?.simulated)} /></div>
      <p><b>{units(c.quantity, c.unitLabel)}</b></p>
      {c.cost && <CostLines c={c} />}
      {c.status === 'PAYMENT_PENDING' && (
        <p className="alert wait"><b>Payment pending. You have not been charged.</b> Mobile-money payment is not available yet
          {g.paymentDeadline ? `; the payment window closes ${dateTime(g.paymentDeadline)}` : ''}.</p>
      )}
      {error && <ErrorBox error={error} />}
      {editable && (
        <form className="row wrap-row" onSubmit={(e) => { e.preventDefault(); void run(async () => { await api(`/commitments/${c.id}`, { method: 'PATCH', body: { quantity: qty }, idempotencyKey: newKey() }); await changed(); }); }}>
          <input type="number" min={1} max={g.maxQuantityPerUser ?? undefined} required aria-label="New quantity" value={qty || ''} onChange={(e) => setQty(Number(e.target.value))} />
          <button className="btn ghost" disabled={busy || qty === c.quantity}>Update quantity</button>
          {!leaving ? <button type="button" className="btn link danger" onClick={() => setLeaving(true)}>Cancel booking</button>
            : <button type="button" className="btn danger" disabled={busy} onClick={() => run(async () => { await api(`/commitments/${c.id}`, { method: 'DELETE' }); await changed(); })}>Yes, cancel it</button>}
        </form>
      )}
      <Link to="/dashboard" className="small">View in my dashboard →</Link>
    </div>
  );
}

export function CostLines({ c }: { c: Commitment }) {
  const k = c.cost!;
  return (
    <dl className="facts">
      <dt>Unit price</dt><dd>{money(k.unitPrice, c.currency)}</dd>
      <dt>Goods</dt><dd>{money(k.goodsTotal, c.currency)}</dd>
      <dt>Shared costs</dt><dd>{money(k.sharedCostShare, c.currency)}</dd>
      <dt>Platform fee</dt><dd>{money(k.platformFee, c.currency)}</dd>
      <dt><b>{k.binding ? 'Final total' : 'Estimated total'}</b></dt><dd><b>{money(k.total, c.currency)}</b></dd>
    </dl>
  );
}

function Manage({ g, changed }: { g: Group; changed: () => Promise<void> }) {
  const [people, setPeople] = useState<Participant[] | null>(null);
  const [cancelling, setCancelling] = useState(false);
  const { busy, error, run } = useAction();
  const act = (path: string) => run(async () => { await api(`/groups/${g.id}/${path}`, { method: 'POST' }); setCancelling(false); await changed(); });
  return (
    <div className="card pad stack">
      <h2>Organiser tools</h2>
      {error && <ErrorBox error={error} />}
      <div className="row wrap-row">
        <button className="btn ghost small" disabled={busy} onClick={() => run(async () => setPeople(await api<Participant[]>(`/groups/${g.id}/participants`)))}>Show participants</button>
        {g.status === 'DRAFT' && <button className="btn small" disabled={busy} onClick={() => act('publish')}>Publish</button>}
        {g.status === 'TARGET_REACHED' && <button className="btn small" disabled={busy} onClick={() => act('lock')}>Lock price now</button>}
        {['DRAFT', 'OPEN', 'TARGET_REACHED'].includes(g.status) && (!cancelling
          ? <button className="btn link danger small" onClick={() => setCancelling(true)}>Cancel group</button>
          : <button className="btn danger small" disabled={busy} onClick={() => act('cancel')}>Yes, cancel the group</button>)}
      </div>
      {people && (people.length === 0 ? <p className="muted">No participants yet.</p> : (
        <table><thead><tr><th>Name</th><th>Quantity</th><th>Status</th></tr></thead>
          <tbody>{people.map((p) => <tr key={p.userId}><td>{p.displayName}</td><td>{p.quantity}</td><td>{commitmentStatus(p.commitmentStatus)[0]}</td></tr>)}</tbody></table>
      ))}
    </div>
  );
}
