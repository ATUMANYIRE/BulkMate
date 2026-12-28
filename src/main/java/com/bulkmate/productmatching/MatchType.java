package com.bulkmate.productmatching;

public enum MatchType {
    /** Same GTIN (or MPN+brand, or same-store SKU). */
    EXACT_IDENTIFIER,
    /** Same normalised brand + product name + identical variant (size/pack/attributes). */
    EXACT_BRAND_PRODUCT,
    /** Same brand + product family, but a different size/pack/colour: kept as a distinct variant. */
    NEW_VARIANT_OF_KNOWN_PRODUCT,
    /** Near-identical names with compatible attributes, needs human confirmation. */
    ATTRIBUTE_MATCH,
    /** Similar names only, needs human confirmation. */
    SIMILARITY,
    NONE
}
