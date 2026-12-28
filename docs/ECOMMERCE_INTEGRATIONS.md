# E-commerce integrations

BulkMate accepts **any product URL**. It does not claim to buy from retailers: what is implemented is *reading public product pages* safely and turning them into
catalog data. Purchasing is done from a **supplier** (see below), never by scripting a retailer's checkout.

## What is implemented and tested

Pipeline (`ProductExtractionService`): normalise URL → `UrlGuard` → fetch (`PoliteFetcher`: robots + `SafeHttpFetcher`) → detect platform (`StoreDetector`) →
generic structured-data extraction (JSON-LD → microdata → Open Graph → HTML meta) → provider enrichment → `ProductNormalizer` → catalog ingestion + matching.
Every extracted field remembers its source and confidence; prices are stored as **`ADVERTISED_UNVERIFIED`**.

| Provider | What it uses | Credentials | Status |
|---|---|---|---|
| **GENERIC** | JSON-LD / microdata / OpenGraph / meta on any page | none | implemented, tested against fixture stores |
| **SHOPIFY** | public `/products/<handle>.js` (variants, SKU, prices, availability) | none | implemented, tested |
| **WOOCOMMERCE** | public Store API `/wp-json/wc/store/v1/products` | none | implemented, tested |
| **MAGENTO** | structured data + `text/x-magento-init` configurable-product data on the public page | none for page data. The Magento REST catalog API needs an integration token | page extraction implemented and tested; **authenticated API client NOT implemented** |
| **BIGCOMMERCE** | structured data + SKU/currency from the page | none for page data. Storefront/Catalog API needs credentials | page extraction implemented and tested; **authenticated API client NOT implemented** |

`GET /api/v1/ecommerce/providers` reports this honestly per provider (`integrationMode`, `requiresCredentials`, whether credentials are configured, notes).
Credential slots exist at `bulkmate.ecommerce.providers.<code>.{base-url,access-token,client-id,client-secret}` (env-backed) but nothing uses them yet.

Not supported: pages that need JavaScript rendering to expose any product data; stores that block bots (reported as `BLOCKED_BY_SITE`); Amazon/eBay/Walmart-style marketplaces
(they forbid scraping and require their own partner APIs; none is integrated).

## Matching (`productmatching`)
1. **Exact**: same GTIN, or same MPN + brand, or same SKU within one store → the existing variant is reused (no duplicate).
2. **Probable**: identical normalised brand + product family + variant key.
3. **Same product, different variant** (size/pack/colour): kept as separate variants of one product.
4. **Suggested**: similar name/brand/measure/attributes scored 0..1 (threshold 0.6) → stored as a *suggestion* only; **a human must confirm** (submitter or admin). Confirming is refused for incompatible variants (`409 INCOMPATIBLE_VARIANTS`).
5. **Different**: different brand, size or pack are never suggested or merged. Matching never relies on the name alone and requires a known brand for name matches.

## Where supplier integration fits
A retailer page tells BulkMate *what the product is* and gives an **advertised retail reference price** for savings comparisons. The **price the group pays** comes from tiers that are either the organizer's
`ESTIMATED` figures or a **`SUPPLIER_QUOTED`** offer from a registered supplier, and the **verified** cost comes from the purchase order the supplier confirms. Supplier fulfilment is `MANUAL`
(a person confirms through the supplier API) or `SIMULATED` (local development only). A supplier `API` integration mode is intentionally rejected until one is built.
