package com.bulkmate.ecommerce;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.ecommerce.ExtractedProduct.Field;
import com.bulkmate.ecommerce.ExtractedProduct.Variant;
import com.bulkmate.ecommerce.NormalizedProduct.NormalizedVariant;
import java.math.BigDecimal;
import java.net.URI;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

/** Cleans raw extraction output into a {@link NormalizedProduct}: validated identifiers/currency, parsed measures, deterministic keys. */
@Component
@RequiredArgsConstructor
public class ProductNormalizer {
    private static final Pattern TITLE_SPLIT = Pattern.compile("\\s+[|–—-]\\s+|\\s*[|]\\s*");
    private static final int MAX_IMAGES = 10;
    private final Clock clock;

    public NormalizedProduct normalize(ExtractedProduct x, URI finalUri, URI canonicalUri, String providerCode) {
        List<String> warnings = new ArrayList<>(x.warnings());
        String name = cleanName(x, warnings);
        if (name == null) throw ApiException.unprocessable("EXTRACTION_FAILED", "No product information could be found on this page");
        String brand = clean(x.string(ExtractedProduct.BRAND));
        String brandKey = brand == null ? null : key(brand);
        MeasureParser.Parsed productMeasure = MeasureParser.parse(name);
        if (productMeasure.ambiguous()) warnings.add("Several different sizes appear in the product title; size left unset");
        String family = familyKey(productMeasure.stripped(), brandKey);

        List<Variant> raw = x.variants().isEmpty() ? List.of(defaultVariant(x)) : x.variants();
        if (raw.size() == 1) raw = List.of(inheritProductLevel(raw.get(0), x));
        String productCurrency = validCurrency(x.string(ExtractedProduct.CURRENCY));
        List<NormalizedVariant> variants = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        int selected = 0;
        for (Variant v : raw) {
            NormalizedVariant nv = variant(v, name, productMeasure, productCurrency, warnings);
            if (!seenKeys.add(nv.variantKey())) {
                warnings.add("Duplicate variant skipped: " + nv.variantKey());
                continue;
            }
            if (v.selected()) selected = variants.size();
            variants.add(nv);
        }

        Map<String, Map<String, Object>> provenance = new LinkedHashMap<>();
        for (Map.Entry<String, Field> e : x.fields().entrySet()) {
            provenance.put(e.getKey(), Map.of("source", e.getValue().source().name(), "confidence", e.getValue().confidence()));
        }
        Field nameField = x.field(ExtractedProduct.NAME);
        Map<String, Object> specs = new LinkedHashMap<>(x.specifications());
        String canonical = canonicalUri != null ? canonicalUri.toString() : finalUri.toString();
        return new NormalizedProduct(name, family, brand, brandKey, clean(x.string(ExtractedProduct.DESCRIPTION)), images(x.list(ExtractedProduct.IMAGES)),
                clean(x.string(ExtractedProduct.CATEGORY)), specs, canonical, finalUri.toString(), finalUri.getHost(), providerCode,
                variants, selected, nameField.source().name(), BigDecimal.valueOf(x.confidence()), provenance, warnings, Instant.now(clock));
    }

    private Variant defaultVariant(ExtractedProduct x) {
        return new Variant(null, null, x.string(ExtractedProduct.SKU), x.string(ExtractedProduct.GTIN), x.string(ExtractedProduct.MPN),
                x.decimal(ExtractedProduct.PRICE), x.string(ExtractedProduct.CURRENCY), x.string(ExtractedProduct.AVAILABILITY), Map.of(), true, ExtractedProduct.Source.HTML_META);
    }

    /** A page with exactly one variant: fill gaps from the product-level data (still no invention, same page). */
    private Variant inheritProductLevel(Variant v, ExtractedProduct x) {
        return new Variant(v.externalId(), v.name(), v.sku() != null ? v.sku() : x.string(ExtractedProduct.SKU),
                v.gtin() != null ? v.gtin() : x.string(ExtractedProduct.GTIN), v.mpn() != null ? v.mpn() : x.string(ExtractedProduct.MPN),
                v.price() != null ? v.price() : x.decimal(ExtractedProduct.PRICE), v.currency() != null ? v.currency() : x.string(ExtractedProduct.CURRENCY),
                v.availability() != null ? v.availability() : x.string(ExtractedProduct.AVAILABILITY), v.options(), true, v.source());
    }

    private NormalizedVariant variant(Variant v, String productName, MeasureParser.Parsed productMeasure, String productCurrency, List<String> warnings) {
        Map<String, String> attrs = new TreeMap<>();
        if (v.options() != null) v.options().forEach((k, val) -> {
            if (k != null && val != null && !val.isBlank() && !val.equalsIgnoreCase("default title")) attrs.put(key(k), val.trim().toLowerCase(Locale.ROOT));
        });
        String variantName = clean(v.name());
        String measureText = (variantName == null ? "" : variantName + " ") + String.join(" ", attrs.values());
        MeasureParser.Parsed m = MeasureParser.parse(measureText);
        if (m.ambiguous()) warnings.add("Variant size is ambiguous; left unset");
        BigDecimal mv = m.hasMeasure() ? m.value() : productMeasure.value();
        String mu = m.hasMeasure() ? m.unit() : productMeasure.unit();
        int pack = m.packQuantity() > 1 ? m.packQuantity() : productMeasure.packQuantity();
        // A measure that appears as an option value ("500ml") is the variant's size and is not also a free attribute.
        attrs.values().removeIf(val -> MeasureParser.parse(val).hasMeasure() && MeasureParser.parse(val).stripped().isBlank());

        String gtin = null, gtinFormat = null;
        if (v.gtin() != null) {
            Gtin.Parsed g = Gtin.parse(v.gtin());
            if (g == null) warnings.add("Ignored an invalid barcode (bad length or check digit)");
            else {
                gtin = g.canonical14();
                gtinFormat = g.format();
            }
        }
        String currency = validCurrency(v.currency());
        if (currency == null) currency = productCurrency;
        BigDecimal price = v.price();
        if (price != null && currency == null) {
            warnings.add("A price was found without a currency and was discarded");
            price = null;
        }
        String vk = variantKey(mv, mu, pack, attrs);
        return new NormalizedVariant(v.externalId(), variantName != null ? variantName : productName, clean(v.sku()), gtin, gtinFormat, clean(v.mpn()),
                price, price == null ? null : currency, v.availability(), mv, mu, pack, attrs, vk);
    }

    public static String variantKey(BigDecimal mv, String mu, int pack, Map<String, String> attrs) {
        StringBuilder sb = new StringBuilder("m:").append(mv == null ? "-" : mv.stripTrailingZeros().toPlainString() + mu).append("|p:").append(pack);
        new TreeMap<>(attrs).forEach((k, val) -> sb.append('|').append(k).append('=').append(val));
        return sb.length() > 300 ? sb.substring(0, 300) : sb.toString();
    }

    private String cleanName(ExtractedProduct x, List<String> warnings) {
        Field f = x.field(ExtractedProduct.NAME);
        if (f == null) return null;
        String name = clean(f.value().toString());
        if (name == null) return null;
        if (f.source() == ExtractedProduct.Source.HTML_TITLE) {
            // "Product | Store" - keep the longest segment as the product name
            String best = Arrays.stream(TITLE_SPLIT.split(name)).max(java.util.Comparator.comparingInt(String::length)).orElse(name).trim();
            warnings.add("Product name was derived from the page title");
            name = best;
        }
        return name.length() > 500 ? name.substring(0, 500) : name;
    }

    private List<String> images(List<String> in) {
        return in.stream().map(String::trim).filter(u -> u.startsWith("https://") || u.startsWith("http://")).distinct().limit(MAX_IMAGES).toList();
    }

    private String validCurrency(String c) {
        if (c == null || c.isBlank()) return null;
        try {
            return Currency.getInstance(c.trim().toUpperCase(Locale.ROOT)).getCurrencyCode();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String clean(String s) {
        if (s == null) return null;
        String t = Jsoup.parse(s).text().replaceAll("\\s+", " ").trim();
        return t.isEmpty() ? null : t;
    }

    /** Lower-case ASCII alphanumerics separated by single spaces: stable across punctuation, accents and case. */
    public static String key(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
        return n.replace("&", " and ").replaceAll("[^a-z0-9]+", " ").trim();
    }

    static String familyKey(String nameWithoutMeasure, String brandKey) {
        String k = key(nameWithoutMeasure);
        if (brandKey != null && !brandKey.isEmpty()) {
            k = (" " + k + " ").replace(" " + brandKey + " ", " ").trim().replaceAll("\\s+", " ");
        }
        return k.isEmpty() ? key(nameWithoutMeasure) : k;
    }
}
