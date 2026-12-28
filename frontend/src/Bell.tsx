import { useEffect, useState } from 'react';
import { api } from './api/client';
import type { Notification, Page } from './api/types';
import { bodyOf, linkOf } from './pages/Notifications';
import { Link } from './ui';

/** Polls every 8 s and pops up whatever is new, so bookers see each other's bookings without reloading. */
export default function Bell({ path }: { path: string }) {
  const [unread, setUnread] = useState(0);
  const [toast, setToast] = useState<Notification | null>(null);
  useEffect(() => {
    let last: number | null = null, stopped = false;
    const check = async () => {
      if (document.hidden) return;
      try {
        const { unread } = await api<{ unread: number }>('/notifications/unread-count');
        if (stopped) return;
        setUnread(unread);
        if (last !== null && unread > last) {
          const page = await api<Page<Notification>>('/notifications?unread=true&size=1');
          if (!stopped && page.items[0]) setToast(page.items[0]);
        }
        last = unread;
      } catch { /* the next tick tries again */ }
    };
    void check();
    const t = setInterval(check, 8_000);
    return () => { stopped = true; clearInterval(t); };
  }, [path === '/notifications']);
  return (
    <>
      <Link to="/notifications" className="bell" aria-label={`Notifications, ${unread} unread`}>
        <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden><path d="M6 8a6 6 0 1 1 12 0c0 7 3 7 3 9H3c0-2 3-2 3-9M10 21h4" /></svg>
        {unread > 0 && path !== '/notifications' && <span className="dot">{unread > 9 ? '9+' : unread}</span>}
      </Link>
      {toast && (
        <div className="toast" role="status">
          <Link to={linkOf(toast)} onClickCapture={() => setToast(null)}><b>{toast.title}</b><br />{bodyOf(toast)}</Link>
          <button className="btn link" aria-label="Dismiss" onClick={() => setToast(null)}>✕</button>
        </div>
      )}
    </>
  );
}
