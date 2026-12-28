package com.bulkmate.ecommerce;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Retailer-independent product description. This is the only shape the catalog and group-buying code ever sees. */
public record NormalizedProduct(
        String name, String familyKey, String brand, String brandKey, String description, List<String> images,
        String categoryHint, Map<String, Object> specifications,
        String canonicalUrl, String sourceUrl, String storeHost, String providerCode,
        List<NormalizedVariant> variants, int selectedVariant,
        String extractionSource, BigDecimal confidence, Map<String, Map<String, Object>> provenance,
        List<String> warnings, Instant extractedAt) {

    public record NormalizedVariant(
            String externalId, String name, String sku, String gtin, String gtinFormat, String mpn,
            BigDecimal price, String currency, String availability,
            BigDecimal measureValue, String measureUnit, int packageQuantity,
            Map<String, String> attributes, String variantKey) {}
}
