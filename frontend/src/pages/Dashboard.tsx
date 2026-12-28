import type { FormEvent } from 'react';
import { api, logout } from '../api/client';
import type { Address, Commitment, Group, Order, Page, PaymentIntent } from '../api/types';
import { commitmentStatus, date, groupStatus, money, orderStatus, units } from '../format';
import { Badge, Empty, ErrorBox, Field, Link, Loaded, navigate, useAction, useLoad, useUser } from '../ui';

export default function Dashboard() {
  const user = useUser()!;
  const q = useLoad(async () => {
    const [commitments, orders, intents, groups] = await Promise.all([
      api<Page<Commitment>>('/commitments?size=50'),
      api<Page<Order>>('/orders?size=50'),
      api<Page<PaymentIntent>>('/payments/intents?size=100'),
      api<Page<Group>>('/groups?mine=true&size=100'),
    ]);
    const byId = new Map(groups.items.map((g) => [g.id, g]));
    // "mine" only covers live commitments; fetch the groups behind withdrawn or refunded ones
    const missing = [...new Set(commitments.items.map((c) => c.groupId))].filter((id) => !byId.has(id));
    for (const g of await Promise.all(missing.map((id) => api<Group>(`/groups/${id}`).catch(() => null)))) if (g) byId.set(g.id, g);
    return { commitments: commitments.items, orders: orders.items, intents: intents.items, groups: groups.items, byId };
  }, [user.id]);

  return (
    <div className="wrap section stack">
      <h1>Hello, {user.displayName}</h1>
      <Loaded q={q}>{({ commitments, orders, intents, groups, byId }) => {
        const active = groups.filter((g) => !['COMPLETED', 'FAILED', 'CANCELLED'].includes(g.status));
        const done = groups.filter((g) => !active.includes(g));
        const outcomes = [...done, ...[...byId.values()].filter((g) => !groups.includes(g) && ['COMPLETED', 'FAILED', 'CANCELLED'].includes(g.status))];
        const simulated = new Set(intents.filter((i) => i.simulated).map((i) => i.commitmentId));
        const simulatedGroups = new Set(intents.filter((i) => i.simulated).map((i) => i.groupId));
        return (
          <>
            <Section title="Active groups">
              {active.length === 0 ? <Empty title="You are not in an active group"><Link to="/groups">Find one</Link></Empty>
                : <List>{active.map((g) => <Row key={g.id} to={`/groups/${g.id}`} title={g.title} sub={`${g.committedQuantity}/${units(g.targetQuantity, g.unitLabel)}${g.organizer.id === user.id ? ' · you organise' : ''}`} badge={groupStatus(g.status)} />)}</List>}
            </Section>
            <Section title="My bookings">
              {commitments.length === 0 ? <Empty title="No bookings yet">Booking costs nothing until a group locks.</Empty>
                : <List>{commitments.map((c) => <Row key={c.id} to={`/groups/${c.groupId}`} title={byId.get(c.groupId)?.title ?? 'Group'}
                    sub={`${units(c.quantity, c.unitLabel)}${c.cost ? ` · ${c.cost.binding ? '' : 'est. '}${money(c.cost.total, c.currency)}` : ''}`} badge={commitmentStatus(c.status, simulated.has(c.id))} />)}</List>}
            </Section>
            <Section title="Orders">
              {orders.length === 0 ? <Empty title="No orders yet">Orders appear after a group is funded.</Empty>
                : <List>{orders.map((o) => <Row key={o.id} to={`/orders/${o.id}`} title={o.groupTitle} sub={`${o.allocatedQuantity || o.quantity} units · ${date(o.createdAt)}${simulatedGroups.has(o.groupId) ? ' · simulated payment' : ''}`} badge={orderStatus(o.status)} />)}</List>}
            </Section>
            {outcomes.length > 0 && <Section title="Group outcomes"><List>{outcomes.map((g) => <Row key={g.id} to={`/groups/${g.id}`} title={g.title} sub={`${g.participantCount} buyers`} badge={groupStatus(g.status)} />)}</List></Section>}
          </>
        );
      }}</Loaded>
      <Account />
    </div>
  );
}

const Section = ({ title, children }: { title: string; children: React.ReactNode }) => <section><h2>{title}</h2>{children}</section>;
const List = ({ children }: { children: React.ReactNode }) => <ul className="card list">{children}</ul>;
function Row({ to, title, sub, badge }: { to: string; title: string; sub: string; badge: ReturnType<typeof groupStatus> }) {
  return <li><Link to={to} className="row between"><span><b>{title}</b><br /><span className="small muted">{sub}</span></span><Badge label={badge} /></Link></li>;
}

function Account() {
  const user = useUser()!;
  const q = useLoad(() => api<Address[]>('/users/me/addresses'), [user.id]);
  const resend = useAction();
  return (
    <Section title="Account">
      <div className="card pad stack">
        <dl className="facts">
          <dt>Email</dt><dd>{user.email} {user.emailVerified ? '(verified)' : '(not verified)'}</dd>
          <dt>Phone</dt><dd>{user.phone ?? '—'}</dd>
        </dl>
        {!user.emailVerified && <div><button className="btn ghost small" disabled={resend.busy} onClick={() => resend.run(() => api('/auth/verify-email/resend', { method: 'POST' }))}>Resend verification email</button></div>}
        {resend.error && <ErrorBox error={resend.error} />}
        <h3>Delivery addresses</h3>
        <Loaded q={q}>{(a) => (
          <>
            {a.length === 0 ? <p className="muted small">None yet. Needed only for delivery groups.</p>
              : <ul>{a.map((x) => <li key={x.id}>{x.recipientName}, {x.line1}, {x.city}{x.isDefault ? ' (default)' : ''}</li>)}</ul>}
            <details><summary>Add an address</summary><AddressForm saved={() => void q.reload()} /></details>
          </>
        )}</Loaded>
        <div><button className="btn ghost" onClick={() => { void logout(); navigate('/'); }}>Sign out</button></div>
      </div>
    </Section>
  );
}

/** Not a <form> element: it is also shown inside the join form. */
export function AddressForm({ saved }: { saved: (a: Address) => void }) {
  const { busy, error, run } = useAction();
  const submit = (e: FormEvent<HTMLButtonElement>) => {
    const box = e.currentTarget.closest('.address')!;
    const inputs = [...box.querySelectorAll('input')];
    if (!inputs.every((i) => i.reportValidity())) return;
    const f = Object.fromEntries(inputs.map((i) => [i.name, i.value]));
    void run(async () => saved(await api<Address>('/users/me/addresses', { method: 'POST', body: { ...f, countryCode: 'RW', makeDefault: true } })));
  };
  return (
    <div className="address stack">
      <Field label="Recipient name"><input name="recipientName" required maxLength={100} /></Field>
      <Field label="Street / area"><input name="line1" required maxLength={200} /></Field>
      <Field label="City"><input name="city" required maxLength={100} defaultValue="Kigali" /></Field>
      <Field label="Phone"><input name="phone" type="tel" maxLength={32} /></Field>
      {error && <ErrorBox error={error} />}
      <button type="button" className="btn ghost" disabled={busy} onClick={submit}>Save address</button>
    </div>
  );
}
