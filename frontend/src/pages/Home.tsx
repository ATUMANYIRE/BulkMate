import { useEffect, useRef, useState, type ReactNode } from 'react';
import { api } from '../api/client';
import { compare } from '../compare';
import { productCards, type Card } from '../data';
import { money, storeName } from '../format';
import { Empty, ErrorBox, Link, Loaded, ProductCard, ProductImage, Tabs, left, navigate, useAction, useLoad, useUser } from '../ui';

export default function Home() {
  const q = useLoad(() => productCards({ size: '100' }), []);
  return <Loaded q={q}>{({ cards, page }) => <Shop cards={cards} total={page.totalElements} />}</Loaded>;
}

/** Which act of the story is on screen, and how far the "fill the group" act has been scrolled (0 to 1). */
function useStory() {
  const ref = useRef<HTMLDivElement>(null);
  const [state, setState] = useState({ act: 0, fill: 0 });
  useEffect(() => {
    const read = () => {
      const acts = [...(ref.current?.querySelectorAll<HTMLElement>('.act') ?? [])];
      const mark = innerHeight * 0.75;
      let act = 0;
      acts.forEach((el, i) => {
        const r = el.getBoundingClientRect();
        if (r.top < mark) { act = i; el.classList.add('in'); }
      });
      const r = acts[2]?.getBoundingClientRect();
      const fill = r ? Math.round(Math.min(1, Math.max(0, (mark - r.top) / r.height)) * 20) / 20 : 0;
      setState((s) => (s.act === act && s.fill === fill ? s : { act, fill }));
    };
    read();
    addEventListener('scroll', read, { passive: true });
    addEventListener('resize', read);
    return () => { removeEventListener('scroll', read); removeEventListener('resize', read); };
  }, []);
  return { ref, ...state };
}

const Act = ({ step, copy, title, children }: { step?: string; copy?: ReactNode; title?: string; children?: ReactNode }) => (
  <section className="act">
    {step && <p className="step fade">{step}</p>}
    {copy && <p className="copy fade d1">{copy}</p>}
    {title && (step ? <h2 className="head"><span className="line"><span>{title}</span></span></h2> : <h1 className="head"><span className="line"><span>{title}</span></span></h1>)}
    {children}
  </section>
);

function Story({ deal }: { deal: Card }) {
  const { ref, act, fill } = useStory();
  const g = deal.group!;
  const c = compare(g, 1);
  const store = deal.listing ? storeName(deal.listing.storeHost) : 'the store';
  const slots = Math.min(24, g.targetQuantity);
  const taken = Math.round((g.committedQuantity / g.targetQuantity) * slots);
  const preview = taken + Math.round((slots - taken) * fill);
  const note = ['straight from the shop', 'book yours, pay nothing', left(g) ? `${left(g)} more to go` : 'target reached', 'cheaper together'][act];
  return (
    <div className="story wrap" ref={ref}>
      <div className="acts">
        <Act copy={<>Rice, sofas, phones and more,<br />from shops you know.</>} title="Buy Together" />
        <Act step="01" copy={<>Pick something real and<br />book as many as you want.</>} title="Book yours" />
        <Act step="02" copy={<>Friends join from your link<br />and see what is left.</>} title="Fill the group" />
        <Act step="03">
          <div className="offer fade d1">
            <h2>{deal.product.name}</h2>
            <p>
              {c.alone != null && c.alone > c.best
                ? <>Alone you pay <s>{money(c.alone, g.currency)}</s> at {store}. Together it is {money(c.best, g.currency)} if {c.at} are booked: the organiser’s target, not a store offer.</>
                : <>Listed by {store}. Book now and pay nothing until the group locks.</>}
            </p>
            <div className="tags"><span>{g.committedQuantity} of {g.targetQuantity} booked</span><span className="hot">{left(g) === 0 ? 'Target reached' : `${left(g)} left`}</span><span>Free to book</span></div>
            <div className="row between wrap-row">
              <b className="amount">{money(c.best, g.currency)}</b>
              <Link className="btn" to={`/groups/${g.id}`}>Join this group</Link>
            </div>
          </div>
        </Act>
      </div>

      <div className={`stage act-${act}`}>
        <div className="object">
          <div className="copy-behind" aria-hidden><ProductImage src={deal.product.images[0]} alt="" /></div>
          <div className="front"><ProductImage src={deal.product.images[0]} alt={deal.product.name} /></div>
          <div className="floor" />
        </div>
        <div className="slots" role="img" aria-label={`${g.committedQuantity} of ${g.targetQuantity} booked`}>
          {Array.from({ length: slots }, (_, i) => <i key={i} className={i < taken ? 'taken' : i < preview ? 'next' : ''} />)}
        </div>
        <p className="scribble" key={note}>
          {note}
          <svg viewBox="0 0 62 40" width="62" height="40" aria-hidden><path d="M2 4 C 18 6, 30 30, 56 30 M46 22 L57 30 L47 37" /></svg>
        </p>
      </div>
    </div>
  );
}

const categoriesOf = (cards: Card[]) => [...new Set(cards.flatMap((x) => (x.product.categoryName ? [x.product.categoryName] : [])))].sort();

function Shop({ cards, total }: { cards: Card[]; total: number }) {
  const [tab, setTab] = useState('');
  const [limit, setLimit] = useState(12);
  const filling = cards.filter((c) => c.group).sort((a, b) => b.group!.progressPercent - a.group!.progressPercent);
  const categories = categoriesOf(cards);
  const stores = [...new Set(cards.flatMap((x) => (x.listing ? [x.listing.storeHost] : [])))];
  const shown = tab ? cards.filter((x) => x.product.categoryName === tab) : cards;
  return (
    <>
      {filling[0] ? <Story deal={filling[0]} /> : <div className="wrap section"><h1 className="title">Buy Together</h1><p>Nobody has started a group yet. Pick a product and start one.</p></div>}

      {filling.length > 0 && (
        <section className="wrap section">
          <div className="row between"><h2 className="title">Filling up now</h2><Link to="/groups">All group buys →</Link></div>
          <div className="grid">{filling.slice(0, 4).map((x) => <ProductCard key={x.product.id} {...x} />)}</div>
        </section>
      )}

      <section className="wrap section" id="shop">
        <h2 className="title">Shop the deals</h2>
        {cards.length > 0 && <p className="muted">{total} products from {stores.map(storeName).join(', ')}.</p>}
        <Tabs items={[['', 'Everything'], ...categories.map((x): [string, string] => [x, x])]} value={tab} onChange={(v) => { setTab(v); setLimit(12); }} />
        {cards.length === 0 ? <Empty title="No products yet">Paste a store link below to add the first one.</Empty>
          : <div className="grid" key={tab}>{shown.slice(0, limit).map((x) => <ProductCard key={x.product.id} {...x} />)}</div>}
        {shown.length > limit && <p className="row pager"><button type="button" className="btn ghost" onClick={() => setLimit(limit + 12)}>Show more</button></p>}
        <p className="small muted note">Prices and photos come from each shop’s public product page and may have changed. BulkMate is not affiliated with these shops.</p>
      </section>

      <section className="wrap section">
        <div className="band">
          <h2>Seen it somewhere else?</h2>
          <AddFromStore />
        </div>
      </section>
    </>
  );
}

function AddFromStore() {
  const user = useUser();
  const [url, setUrl] = useState('');
  const { busy, error, run } = useAction();
  return (
    <form className="linkbox" onSubmit={(e) => {
      e.preventDefault();
      if (!user) return navigate('/login?next=/');
      void run(async () => {
        const r = await api<{ product: { id: string } }>('/products/submit', { method: 'POST', body: { url: url.trim() } });
        navigate(`/products/${r.product.id}`);
      });
    }}>
      <label htmlFor="store-url">Product link</label>
      <div className="row">
        <input id="store-url" type="url" required placeholder="https://store.example/product/…" value={url} onChange={(e) => setUrl(e.target.value)} />
        <button className="btn accent" disabled={busy}>{busy ? 'Fetching…' : user ? 'Fetch product' : 'Sign in to fetch'}</button>
      </div>
      {error && <ErrorBox error={error} />}
      <small>Works with many shop sites; some large marketplaces block automated reading.</small>
    </form>
  );
}
