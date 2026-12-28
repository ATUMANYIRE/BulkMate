import { useState } from 'react';
import { api } from '../api/client';
import type { Category } from '../api/types';
import { liveGroups, productCards, productImages } from '../data';
import { storeName } from '../format';
import { Empty, Link, Loaded, ProductCard, navigate, useLoad } from '../ui';

/** Search, category, store and page live in the URL, so results can be shared and the back button works. */
export function ProductList() {
  const params = new URLSearchParams(location.search);
  const [q, category, store] = ['q', 'category', 'store'].map((k) => params.get(k) ?? '');
  const page = Math.max(0, Number(params.get('page')) || 0);
  const go = (changes: Record<string, string>) => {
    const next = new URLSearchParams({ q, category, store, ...changes });
    for (const [k, v] of [...next]) if (!v) next.delete(k);
    navigate(`/products?${next}`);
  };
  const [text, setText] = useState(q);
  const categories = useLoad(() => api<Category[]>('/categories'), []);
  const results = useLoad(() => productCards({ size: '12', page: String(page), ...(q && { q }), ...(category && { categoryId: category }), ...(store && { store }) }), [q, category, store, page]);

  return (
    <div className="wrap section">
      <h1>{store ? `From ${storeName(store)}` : 'Shop'}</h1>
      <form className="row wrap-row filters" role="search" onSubmit={(e) => { e.preventDefault(); go({ q: text.trim(), page: '' }); }}>
        <input type="search" placeholder="Search phones, fridges, laptops…" aria-label="Search products" value={text} onChange={(e) => setText(e.target.value)} />
        {!!categories.data?.length && (
          <select aria-label="Category" value={category} onChange={(e) => go({ category: e.target.value, page: '' })}>
            <option value="">All categories</option>
            {categories.data.map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
          </select>
        )}
        <button className="btn">Search</button>
        {store && <Link to="/products" className="chip">All stores ✕</Link>}
      </form>
      <Loaded q={results}>{({ cards, page: p }) => cards.length === 0 ? <Empty title="No products match">Try another search, or paste a store link on the home page.</Empty> : (
        <>
          <div className="grid">{cards.map((c) => <ProductCard key={c.product.id} {...c} />)}</div>
          {p.totalPages > 1 && (
            <div className="row pager">
              <button className="btn ghost small" disabled={page === 0} onClick={() => go({ page: String(page - 1) })}>Previous</button>
              <span className="small muted">Page {page + 1} of {p.totalPages}</span>
              <button className="btn ghost small" disabled={page + 1 >= p.totalPages} onClick={() => go({ page: String(page + 1) })}>Next</button>
            </div>
          )}
        </>
      )}</Loaded>
    </div>
  );
}

export function GroupList() {
  const q = useLoad(() => Promise.all([liveGroups(), productImages()]), []);
  return (
    <div className="wrap section">
      <h1>Group buys</h1>
      <p className="muted">Soonest to close first.</p>
      <Loaded q={q}>{([g, images]) => g.items.length === 0
        ? <Empty title="No open groups right now"><Link to="/products">Pick a product and start one</Link></Empty>
        : <div className="grid">{g.items.map((x) => <ProductCard key={x.id} group={x} product={{ id: x.productId, name: x.productName, brand: x.brand, description: null, categoryName: null, images: [images.get(x.productId) ?? ''], variants: [] }} />)}</div>}
      </Loaded>
    </div>
  );
}
