package com.bulkmate.ecommerce;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Raw extraction result: every field remembers WHERE it came from and how much we trust that source. Missing data stays
 * missing; nothing is defaulted or invented. Higher-confidence sources replace lower ones; ties keep the first value.
 */
public class ExtractedProduct {
    public enum Source {
        PLATFORM_API(0.95), JSON_LD(0.90), PLATFORM_PAGE_DATA(0.85), MICRODATA(0.80), OPEN_GRAPH(0.70),
        HTML_META(0.55), HTML_TITLE(0.40), URL_PATH(0.25);

        public final double confidence;

        Source(double c) {
            this.confidence = c;
        }
    }

    public record Field(Object value, Source source) {
        public double confidence() {
            return source.confidence;
        }
    }

    public record Variant(String externalId, String name, String sku, String gtin, String mpn, BigDecimal price, String currency,
                          String availability, Map<String, String> options, boolean selected, Source source) {}

    public static final String NAME = "name", DESCRIPTION = "description", BRAND = "brand", PRICE = "price", CURRENCY = "currency",
            AVAILABILITY = "availability", GTIN = "gtin", SKU = "sku", MPN = "mpn", IMAGES = "images", CATEGORY = "category",
            CANONICAL_URL = "canonicalUrl";

    private final Map<String, Field> fields = new LinkedHashMap<>();
    private final List<Variant> variants = new ArrayList<>();
    private final Map<String, String> specifications = new LinkedHashMap<>();
    private final List<String> warnings = new ArrayList<>();

    public void put(String key, Object value, Source source) {
        if (value == null || (value instanceof String s && s.isBlank()) || (value instanceof List<?> l && l.isEmpty())) return;
        Field cur = fields.get(key);
        if (cur == null || source.confidence > cur.confidence()) fields.put(key, new Field(value, source));
    }

    public Field field(String key) {
        return fields.get(key);
    }

    public String string(String key) {
        Field f = fields.get(key);
        return f == null ? null : f.value().toString();
    }

    public BigDecimal decimal(String key) {
        Field f = fields.get(key);
        return f != null && f.value() instanceof BigDecimal b ? b : null;
    }

    @SuppressWarnings("unchecked")
    public List<String> list(String key) {
        Field f = fields.get(key);
        return f != null && f.value() instanceof List<?> l ? (List<String>) l : List.of();
    }

    public Map<String, Field> fields() {
        return fields;
    }

    public List<Variant> variants() {
        return variants;
    }

    public Map<String, String> specifications() {
        return specifications;
    }

    public List<String> warnings() {
        return warnings;
    }

    public void warn(String w) {
        if (!warnings.contains(w)) warnings.add(w);
    }

    /** Weighted trust score 0..1. Absent fields contribute zero, so thin pages score low instead of being trusted blindly. */
    public double confidence() {
        double identifier = Math.max(conf(GTIN), Math.max(conf(SKU), conf(MPN)));
        double score = 0.25 * conf(NAME) + 0.20 * conf(PRICE) + 0.10 * conf(CURRENCY) + 0.10 * conf(IMAGES)
                + 0.10 * conf(BRAND) + 0.15 * identifier + 0.10 * conf(DESCRIPTION);
        return Math.round(score * 1000.0) / 1000.0;
    }

    private double conf(String key) {
        Field f = fields.get(key);
        return f == null ? 0 : f.confidence();
    }
}
