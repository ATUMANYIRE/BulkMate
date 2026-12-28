import { api } from '../api/client';
import type { Group, OrderException, Page } from '../api/types';
import { groupStatus, units } from '../format';
import { Badge, Link, Loaded, useLoad } from '../ui';

/** Read-only operations view. Every call is authorised by the server; hiding the link is only cosmetic. */
export default function Admin() {
  const q = useLoad(() => Promise.all([
    api<{ byStatus?: Record<string, number> }>('/admin/analytics/groups'),
    api<Page<Group>>('/admin/groups?size=50&sort=createdAt,desc'),
    api<Page<OrderException>>('/admin/exceptions?size=20'),
  ]), []);
  return (
    <div className="wrap section stack">
      <h1>Operations</h1>
      <Loaded q={q}>{([stats, groups, exceptions]) => (
        <>
          {stats.byStatus && <div className="row wrap-row">{Object.entries(stats.byStatus).map(([s, n]) => <div key={s} className="card pad"><b className="price">{n}</b><br /><span className="small muted">{groupStatus(s)[0]}</span></div>)}</div>}
          <h2>Groups</h2>
          <ul className="card list">{groups.items.map((g) => <li key={g.id}><Link to={`/groups/${g.id}`} className="row between"><span><b>{g.title}</b><br /><span className="small muted">{g.committedQuantity}/{units(g.targetQuantity, g.unitLabel)} · {g.organizer.displayName}</span></span><Badge label={groupStatus(g.status)} /></Link></li>)}</ul>
          <h2>Open fulfilment exceptions</h2>
          {exceptions.items.length === 0 ? <p className="muted">None.</p> : <ul className="card list">{exceptions.items.map((x) => <li key={x.id}><div className="pad"><b>{x.type}</b> · {x.description}</div></li>)}</ul>}
        </>
      )}</Loaded>
    </div>
  );
}
