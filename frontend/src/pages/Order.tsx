import { useState } from 'react';
import { api } from '../api/client';
import type { Order, Page, PaymentIntent } from '../api/types';
import { date, dateTime, money, orderStatus } from '../format';
import { Badge, ErrorBox, Link, Loaded, useAction, useLoad } from '../ui';

export default function OrderDetail({ id }: { id: string }) {
  const q = useLoad(async () => {
    const [o, intents] = await Promise.all([api<Order>(`/orders/${id}`), api<Page<PaymentIntent>>('/payments/intents?size=100')]);
    return { o, simulated: intents.items.some((i) => i.groupId === o.groupId && i.simulated) };
  }, [id]);
  const action = useAction();
  const [reporting, setReporting] = useState(false);

  return (
    <div className="wrap section narrow stack">
      <Link to="/dashboard" className="small">← My dashboard</Link>
      <Loaded q={q}>{({ o, simulated }) => {
        const shipment = o.shipments[o.shipments.length - 1];
        const done = o.status === 'DELIVERED';
        const steps: [string, boolean][] = [
          ['Order created', true],
          ['Stock allocated', o.allocatedQuantity > 0],
          [o.fulfillmentType === 'PICKUP' ? 'Ready for pickup' : 'Shipped', done || o.status === 'SHIPPED' || o.status === 'READY_FOR_PICKUP'],
          [o.fulfillmentType === 'PICKUP' ? 'Collected' : 'Delivered', done],
        ];
        return (
          <>
            <div className="row between wrap-row"><h1>{o.groupTitle}</h1><Badge label={orderStatus(o.status)} /></div>
            {simulated && <p className="alert wait">Demonstration order: its payment was <b>simulated</b>. No money moved.</p>}
            {['CANCELLED', 'REFUNDED', 'EXCEPTION'].includes(o.status) ? null : (
              <ol className="timeline card pad">{steps.map(([label, hit]) => <li key={label} className={hit ? 'hit' : ''}>{label}<span className="sr"> {hit ? '(done)' : '(not yet)'}</span></li>)}</ol>
            )}
            <dl className="facts card pad">
              <dt>Ordered</dt><dd>{o.quantity} units on {date(o.createdAt)}</dd>
              <dt>Allocated to you</dt><dd>{o.allocatedQuantity} units</dd>
              <dt>{simulated ? 'Simulated amount' : 'Amount paid'}</dt><dd>{money(o.amountPaid, o.currency)}</dd>
              <dt>{o.fulfillmentType === 'PICKUP' ? 'Pickup at' : 'Deliver to'}</dt>
              <dd>{o.fulfillmentType === 'PICKUP' ? o.pickupLocation : [o.deliveryAddress?.recipientName, o.deliveryAddress?.line1, o.deliveryAddress?.city].filter(Boolean).join(', ')}</dd>
              {o.deliveredAt && <><dt>Delivered</dt><dd>{dateTime(o.deliveredAt)}</dd></>}
            </dl>
            {shipment && (
              <dl className="facts card pad">
                <dt>Shipment</dt><dd>{shipment.status.toLowerCase().replace(/_/g, ' ')}</dd>
                {shipment.carrier && <><dt>Carrier</dt><dd>{shipment.carrier}</dd></>}
                {shipment.trackingNumber && <><dt>Tracking</dt><dd>{shipment.trackingNumber}</dd></>}
                {shipment.shippedAt && <><dt>Shipped</dt><dd>{dateTime(shipment.shippedAt)}</dd></>}
                {shipment.estimatedDelivery && !o.deliveredAt && <><dt>Expected</dt><dd>{dateTime(shipment.estimatedDelivery)}</dd></>}
              </dl>
            )}
            {o.exceptions.map((x) => <p key={x.id} className="alert bad">{x.type.replace(/_/g, ' ')}: {x.description ?? 'No details'} ({x.status.toLowerCase()})</p>)}
            {action.error && <ErrorBox error={action.error} />}
            <div className="row wrap-row">
              {['SHIPPED', 'READY_FOR_PICKUP'].includes(o.status) && (
                <button className="btn" disabled={action.busy} onClick={() => action.run(async () => { await api(`/orders/${o.id}/confirm-receipt`, { method: 'POST' }); await q.reload(); })}>I received my order</button>
              )}
              {!['CANCELLED', 'REFUNDED'].includes(o.status) && <button className="btn ghost" onClick={() => setReporting(!reporting)}>Report a problem</button>}
            </div>
            {reporting && (
              <form className="card pad stack" onSubmit={(e) => {
                e.preventDefault();
                const body = Object.fromEntries(new FormData(e.currentTarget));
                void action.run(async () => { await api(`/orders/${o.id}/exceptions`, { method: 'POST', body }); setReporting(false); await q.reload(); });
              }}>
                <label className="field"><span>Problem</span><select name="type"><option value="DAMAGED">Damaged</option><option value="LOST">Lost</option><option value="UNDELIVERABLE">Undeliverable</option><option value="OTHER">Other</option></select></label>
                <label className="field"><span>Details</span><textarea name="description" maxLength={1000} rows={3} required /></label>
                <button className="btn" disabled={action.busy}>Send report</button>
              </form>
            )}
          </>
        );
      }}</Loaded>
    </div>
  );
}
