import type { Group } from './api/types';
import { compare } from './compare';
import { money } from './format';

/** The two ways to buy, side by side. Group prices below the store price are aims until the group locks. */
export default function Compare({ g, store, qty = 1 }: { g: Group; store: string; qty?: number }) {
  const c = compare(g, qty);
  const m = (n: number) => money(n, g.currency);
  return (
    <div className="versus">
      {c.alone != null && (
        <div className="way alone">
          <h3>Buy alone</h3>
          <b className="amount">{m(c.alone * qty)}</b>
          <ul>
            <li>{store}’s listed price</li>
            <li>You pay the store now</li>
            <li>No waiting for anyone</li>
          </ul>
        </div>
      )}
      <div className="way together">
        <h3>Buy together</h3>
        <b className="amount">{m(c.best * qty)}</b>
        {c.save > 0 && <span className="save">You keep {m(c.save)}</span>}
        <ul>
          {c.locked ? <li>Price (locked) for everyone in the group</li>
            : c.best < c.now ? <li>Target price at {c.at} booked. Today it is {m(c.now * qty)}</li>
            : <li>The group’s price today</li>}
          <li>Nothing to pay when you book</li>
          <li>Waits until the group fills</li>
        </ul>
      </div>
    </div>
  );
}
