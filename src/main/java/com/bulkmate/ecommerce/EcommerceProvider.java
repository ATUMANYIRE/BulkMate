package com.bulkmate.ecommerce;

import java.util.List;

/**
 * One retail platform. Adding a retailer means adding a bean implementing this interface: group-buying code only ever
 * sees {@link NormalizedProduct}. {@link #detect} says how likely the page belongs to this platform; {@link #enrich}
 * layers platform-specific data (variants, exact prices, identifiers) on top of the universal extraction.
 */
public interface EcommerceProvider {
    String code();

    /** @return 0..1 confidence that this page is served by this platform; reasons are appended for explainability. */
    double detect(PageContext ctx, List<String> reasons);

    /** Adds platform data to {@code product}. Must not throw for "data not available": add a warning instead. */
    void enrich(PageContext ctx, ExtractedProduct product);
}
