import { useEffect, useState, useSyncExternalStore } from 'react';
import { refresh } from './api/client';
import Bell from './Bell';
import { Logo } from './Logo';
import Admin from './pages/Admin';
import { ForgotPassword, Login, Register, ResetPassword, VerifyEmail } from './pages/Auth';
import Dashboard from './pages/Dashboard';
import ProductPage from './pages/Group';
import Home from './pages/Home';
import Notifications from './pages/Notifications';
import OrderDetail from './pages/Order';
import { GroupList, ProductList } from './pages/Products';
import { Empty, Link, Loading, useUser } from './ui';

const usePath = () => useSyncExternalStore(
  (cb) => { addEventListener('popstate', cb); return () => removeEventListener('popstate', cb); },
  () => location.pathname + location.search,
);

function page(path: string, signedIn: boolean, admin: boolean) {
  const [, a = '', b] = path.split('?')[0].split('/');
  const guard = (el: React.ReactNode) => signedIn ? el : <Empty title="Please sign in"><Link className="btn" to={`/login?next=${encodeURIComponent(path)}`}>Sign in</Link></Empty>;
  switch (a) {
    case '': return <Home />;
    case 'products': return b ? <ProductPage key={b} productId={b} /> : <ProductList key={path} />;
    case 'groups': return b ? <ProductPage key={b} groupId={b} /> : <GroupList />;
    case 'notifications': return guard(<Notifications />);
    case 'orders': return b ? guard(<OrderDetail key={b} id={b} />) : guard(<Dashboard />);
    case 'dashboard': return guard(<Dashboard />);
    case 'admin': return guard(admin ? <Admin /> : <Empty title="Not available">This area is for administrators.</Empty>);
    case 'login': return <Login />;
    case 'register': return <Register />;
    case 'verify-email': return <VerifyEmail />;
    case 'forgot-password': return <ForgotPassword />;
    case 'reset-password': return <ResetPassword />;
    default: return <Empty title="Page not found"><Link to="/">Go home</Link></Empty>;
  }
}

export default function App() {
  const path = usePath();
  const user = useUser();
  const [ready, setReady] = useState(false);
  useEffect(() => { void refresh().finally(() => setReady(true)); }, []);
  const admin = !!user?.roles.some((r) => r === 'ADMIN' || r === 'SUPER_ADMIN');
  return (
    <>
      <a className="skip" href="#main">Skip to content</a>
      <header>
        <nav className="wrap row between" aria-label="Main">
          <Link to="/" className="logo" aria-label="BulkMate home"><Logo /></Link>
          <div className="row links middle">
            <Link to="/products">Shop</Link>
            <Link to="/groups">Deals</Link>
            {admin && <Link to="/admin">Admin</Link>}
          </div>
          <div className="row links">
            {user && <Bell key={user.id} path={path} />}
            {user ? <Link to="/dashboard" className="btn small accent">My stuff</Link> : <Link to="/login" className="btn small accent">Sign in</Link>}
          </div>
        </nav>
      </header>
      <main id="main">
        {ready ? page(path, !!user, admin) : <Loading />}
      </main>
      <footer>
        <div className="wrap foot">
          <div>
            <Link to="/" className="logo" aria-label="BulkMate home"><Logo /></Link>
            <p>Group buying for Rwanda. Book your share, invite friends, pay less together.</p>
          </div>
          <nav aria-label="Shop">
            <h3>Shop</h3>
            <Link to="/products">All products</Link>
            <Link to="/groups">Group buys</Link>
          </nav>
          <nav aria-label="Account">
            <h3>Account</h3>
            <Link to="/dashboard">My bookings</Link>
            <Link to="/notifications">Notifications</Link>
            {!user && <Link to="/register">Create account</Link>}
          </nav>
          <div>
            <h3>How it works</h3>
            <p>Book free. The group locks at its target. Mobile-money payment is coming; no money is collected yet.</p>
          </div>
        </div>
        <div className="wrap legal">BulkMate · Competition demonstration. Not affiliated with the shops whose public product pages are shown. Franc prices are converted at 1,478 RWF to the dollar.</div>
      </footer>
    </>
  );
}
