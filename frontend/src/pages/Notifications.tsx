import { api } from '../api/client';
import type { Notification, Page } from '../api/types';
import { dateTime } from '../format';
import { Empty, Link, Loaded, useLoad } from '../ui';

/** The backend asks participants to pay once a group locks; there is no way to pay yet, so say so. */
export const bodyOf = (n: Notification) => (n.type === 'PAYMENT_REQUESTED' ? `${n.body} Payments are not connected yet: you have not been charged.` : n.body);
export const linkOf = (n: Notification) => (n.data?.orderId ? `/orders/${n.data.orderId}` : n.data?.groupId ? `/groups/${n.data.groupId}` : '/dashboard');

export default function Notifications() {
  const q = useLoad(async () => {
    const page = await api<Page<Notification>>('/notifications?size=50');
    if (page.items.some((n) => !n.readAt)) await api('/notifications/read-all', { method: 'POST' });
    return page.items;
  }, []);
  return (
    <div className="wrap section narrow">
      <h1>Notifications</h1>
      <Loaded q={q}>{(items) => items.length === 0 ? <Empty title="Nothing yet">You will hear when others book a group you are in.</Empty> : (
        <ul className="card list">{items.map((n) => (
          <li key={n.id} className={n.readAt ? '' : 'unread'}><Link to={linkOf(n)}><b>{n.title}</b><br /><span className="small">{bodyOf(n)}</span><br /><span className="small muted">{dateTime(n.createdAt)}</span></Link></li>
        ))}</ul>
      )}</Loaded>
    </div>
  );
}
