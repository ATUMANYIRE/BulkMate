import { api } from './api/client';
import type { Group, Listing, Page, Product } from './api/types';

export const liveGroups = () => api<Page<Group>>('/groups?status=OPEN&status=TARGET_REACHED&size=50&sort=deadline,asc');
/** Groups carry no image; look them up from the catalogue. Images are decoration, so failure is silent. */
export const productImages = () =>
  api<Page<Product>>('/products?size=100').then((p) => new Map(p.items.map((x) => [x.id, x.images[0]])), () => new Map<string, string>());

// products carry no price; their store listing does. Cached for the session to keep grids cheap.
// shortcut: one request per card (the demo raises the 300/min limit); put the price in the product list before real traffic.
const listings = new Map<string, Promise<Listing | undefined>>();
export function listingOf(productId: string) {
  let l = listings.get(productId);
  if (!l) {
    l = api<Listing[]>(`/products/${productId}/listings`).then(
      (all) => all.find((x) => x.advertisedPrice != null && x.currency) ?? all[0],
      () => { listings.delete(productId); return undefined; },
    );
    listings.set(productId, l);
  }
  return l;
}

export interface Card { product: Product; listing?: Listing; group?: Group }
/** A page of products with their store price and the fullest open group. */
export async function productCards(query: Record<string, string>) {
  const [page, groups] = await Promise.all([api<Page<Product>>(`/products?${new URLSearchParams(query)}`), liveGroups()]);
  const best = new Map<string, Group>();
  for (const g of groups.items) if (!best.has(g.productId) || g.progressPercent > best.get(g.productId)!.progressPercent) best.set(g.productId, g);
  const cards: Card[] = await Promise.all(page.items.map(async (product) => ({ product, listing: await listingOf(product.id), group: best.get(product.id) })));
  return { cards, page, groups: groups.items };
}
