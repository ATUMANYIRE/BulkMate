import type { Group } from './api/types';

/** Buying alone (the store's listed price) against this group, for `qty` items. */
export function compare(g: Pick<Group, 'retailUnitPrice' | 'currentUnitPrice' | 'finalUnitPrice' | 'targetQuantity' | 'tiers'>, qty: number) {
  const locked = g.finalUnitPrice != null;
  const now = g.finalUnitPrice ?? g.currentUnitPrice;
  const lowest = [...g.tiers].sort((a, b) => a.unitPrice - b.unitPrice || a.minQuantity - b.minQuantity)[0];
  const better = !locked && lowest != null && lowest.unitPrice < now;
  const best = better ? lowest.unitPrice : now;
  const alone = g.retailUnitPrice;
  return { alone, now, best, locked, at: better ? lowest.minQuantity : g.targetQuantity, save: alone != null && alone > best ? (alone - best) * qty : 0 };
}
