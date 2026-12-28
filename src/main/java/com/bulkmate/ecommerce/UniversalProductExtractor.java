package com.bulkmate.ecommerce;

import com.bulkmate.ecommerce.ExtractedProduct.Source;
import com.bulkmate.ecommerce.ExtractedProduct.Variant;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

/**
 * Platform-independent extraction: JSON-LD, microdata, Open Graph, then plain HTML metadata. Works on any page and never
 * executes page scripts. Each value is tagged with its source so downstream code can judge reliability.
 */
@Component
public class UniversalProductExtractor {
    private static final int MAX_VARIANTS = 100;
    // Hard limits so a hostile JSON-LD block cannot exhaust memory or stack.
    private final ObjectMapper json = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(40).maxStringLength(200_000).maxNumberLength(50).build()).build());

    public ExtractedProduct extract(Document doc, URI pageUri) {
        ExtractedProduct out = new ExtractedProduct();
        jsonLd(doc, out);
        microdata(doc, out);
        openGraph(doc, out);
        htmlMeta(doc, out, pageUri);
        return out;
    }

    // ---- JSON-LD -----------------------------------------------------------------------------------------------

    private void jsonLd(Document doc, ExtractedProduct out) {
        List<JsonNode> nodes = new ArrayList<>();
        for (Element s : doc.select("script[type~=(?i)^application/ld\\+json]")) {
            try {
                flatten(json.readTree(s.data()), nodes, 0);
            } catch (Exception e) {
                out.warn("Ignored an unreadable JSON-LD block");
            }
        }
        List<JsonNode> products = nodes.stream().filter(n -> isType(n, "Product", "ProductGroup", "IndividualProduct")).toList();
        if (products.isEmpty()) return;
        JsonNode pick = products.stream().filter(n -> isType(n, "ProductGroup")).findFirst()
                .orElseGet(() -> products.stream().filter(n -> n.hasNonNull("name")).findFirst().orElse(products.get(0)));
        if (products.stream().filter(n -> !isType(n, "ProductGroup")).count() > 1 && !pick.has("hasVariant")) {
            out.warn("Page lists several products in structured data; the first was used");
        }
        mapProduct(pick, out);
    }

    private void flatten(JsonNode n, List<JsonNode> acc, int depth) {
        if (n == null || depth > 6) return;
        if (n.isArray()) {
            n.forEach(c -> flatten(c, acc, depth + 1));
        } else if (n.isObject()) {
            acc.add(n);
            if (n.has("@graph")) flatten(n.get("@graph"), acc, depth + 1);
        }
    }

    private boolean isType(JsonNode n, String... types) {
        JsonNode t = n.get("@type");
        if (t == null) return false;
        Set<String> have = new LinkedHashSet<>();
        if (t.isArray()) t.forEach(x -> have.add(x.asText())); else have.add(t.asText());
        for (String want : types) if (have.stream().anyMatch(h -> h.equals(want) || h.endsWith("/" + want))) return true;
        return false;
    }

    private void mapProduct(JsonNode p, ExtractedProduct out) {
        Source src = Source.JSON_LD;
        out.put(ExtractedProduct.NAME, text(p, "name"), src);
        out.put(ExtractedProduct.DESCRIPTION, plain(text(p, "description")), src);
        out.put(ExtractedProduct.BRAND, named(p.get("brand")), src);
        out.put(ExtractedProduct.SKU, text(p, "sku"), src);
        out.put(ExtractedProduct.MPN, text(p, "mpn"), src);
        out.put(ExtractedProduct.GTIN, gtin(p), src);
        out.put(ExtractedProduct.CATEGORY, text(p, "category"), src);
        out.put(ExtractedProduct.CANONICAL_URL, text(p, "url"), src);
        out.put(ExtractedProduct.IMAGES, images(p.get("image")), src);
        List<JsonNode> offers = offers(p.get("offers"));
        applyOffers(offers, p, out);
        JsonNode hv = p.get("hasVariant");
        if (hv != null && hv.isArray()) {
            for (JsonNode v : hv) {
                if (out.variants().size() >= MAX_VARIANTS) break;
                List<JsonNode> vo = offers(v.get("offers"));
                JsonNode o = vo.isEmpty() ? null : vo.get(0);
                Map<String, String> options = new LinkedHashMap<>();
                for (String k : List.of("color", "size", "material", "pattern")) if (v.hasNonNull(k) && v.get(k).isValueNode()) options.put(k, v.get(k).asText());
                JsonNode props = v.get("additionalProperty");
                if (props != null && props.isArray()) for (JsonNode ap : props) if (ap.hasNonNull("name") && ap.hasNonNull("value")) options.put(ap.get("name").asText(), ap.get("value").asText());
                out.variants().add(new Variant(null, text(v, "name"), text(v, "sku"), gtin(v), text(v, "mpn"), o == null ? null : price(o),
                        o == null ? null : text(o, "priceCurrency"), o == null ? null : Availability.normalize(text(o, "availability")), options, false, src));
            }
        }
    }

    /** One offer (or several identical ones) -> product-level price. Several different offers -> variants; no product price is invented. */
    private void applyOffers(List<JsonNode> offers, JsonNode product, ExtractedProduct out) {
        if (offers.isEmpty()) return;
        Set<String> distinct = new LinkedHashSet<>();
        for (JsonNode o : offers) distinct.add(price(o) + "|" + text(o, "priceCurrency"));
        if (distinct.size() == 1) {
            JsonNode o = offers.get(0);
            out.put(ExtractedProduct.PRICE, price(o), Source.JSON_LD);
            out.put(ExtractedProduct.CURRENCY, upper(text(o, "priceCurrency")), Source.JSON_LD);
            out.put(ExtractedProduct.AVAILABILITY, Availability.normalize(text(o, "availability")), Source.JSON_LD);
            return;
        }
        out.warn("Several different prices are offered; per-variant prices were recorded, no single product price");
        for (JsonNode o : offers) {
            if (out.variants().size() >= MAX_VARIANTS) break;
            Map<String, String> options = new LinkedHashMap<>();
            out.variants().add(new Variant(null, text(o, "name"), text(o, "sku"), gtin(o), text(o, "mpn"), price(o), upper(text(o, "priceCurrency")),
                    Availability.normalize(text(o, "availability")), options, false, Source.JSON_LD));
        }
        for (JsonNode o : offers) out.put(ExtractedProduct.CURRENCY, upper(text(o, "priceCurrency")), Source.JSON_LD);
    }

    private List<JsonNode> offers(JsonNode n) {
        List<JsonNode> acc = new ArrayList<>();
        collectOffers(n, acc, 0);
        return acc;
    }

    private void collectOffers(JsonNode n, List<JsonNode> acc, int depth) {
        if (n == null || depth > 3) return;
        if (n.isArray()) {
            n.forEach(c -> collectOffers(c, acc, depth + 1));
        } else if (n.isObject()) {
            if (n.has("offers")) collectOffers(n.get("offers"), acc, depth + 1);
            if (price(n) != null || n.has("price") || n.has("priceSpecification")) acc.add(n);
        }
    }

    private BigDecimal price(JsonNode offer) {
        for (String key : List.of("price", "lowPrice")) {
            JsonNode v = offer.get(key);
            if (v != null && v.isValueNode()) {
                BigDecimal b = PriceParser.parse(v.asText());
                if (b != null) return b;
            }
        }
        JsonNode spec = offer.get("priceSpecification");
        if (spec != null) {
            JsonNode s = spec.isArray() && !spec.isEmpty() ? spec.get(0) : spec;
            if (s.hasNonNull("price")) return PriceParser.parse(s.get("price").asText());
        }
        return null;
    }

    private String gtin(JsonNode n) {
        for (String k : List.of("gtin", "gtin13", "gtin12", "gtin14", "gtin8")) {
            String v = text(n, k);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private List<String> images(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n == null) return out;
        if (n.isTextual()) out.add(n.asText());
        else if (n.isArray()) n.forEach(c -> out.addAll(images(c)));
        else if (n.isObject() && n.hasNonNull("url")) out.add(n.get("url").asText());
        else if (n.isObject() && n.hasNonNull("contentUrl")) out.add(n.get("contentUrl").asText());
        return out;
    }

    private String named(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isTextual()) return n.asText();
        if (n.isArray() && !n.isEmpty()) return named(n.get(0));
        return n.hasNonNull("name") ? n.get("name").asText() : null;
    }

    private String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isValueNode() && !v.isNull() ? v.asText().trim() : null;
    }

    private String plain(String html) {
        return html == null ? null : Jsoup.parse(html).text();
    }

    private String upper(String s) {
        return s == null ? null : s.trim().toUpperCase();
    }

    // ---- Microdata ---------------------------------------------------------------------------------------------

    private void microdata(Document doc, ExtractedProduct out) {
        Element scope = doc.selectFirst("[itemtype~=(?i)schema\\.org/Product]");
        if (scope == null) return;
        Source s = Source.MICRODATA;
        out.put(ExtractedProduct.NAME, prop(scope, "name"), s);
        out.put(ExtractedProduct.DESCRIPTION, prop(scope, "description"), s);
        Element brand = scope.selectFirst("[itemprop=brand]");
        if (brand != null) {
            Element nm = brand.selectFirst("[itemprop=name]");
            out.put(ExtractedProduct.BRAND, nm != null ? value(nm) : value(brand), s);
        }
        out.put(ExtractedProduct.SKU, prop(scope, "sku"), s);
        out.put(ExtractedProduct.MPN, prop(scope, "mpn"), s);
        for (String k : List.of("gtin", "gtin13", "gtin12", "gtin14", "gtin8")) out.put(ExtractedProduct.GTIN, prop(scope, k), s);
        BigDecimal price = PriceParser.parse(prop(scope, "price"));
        out.put(ExtractedProduct.PRICE, price, s);
        out.put(ExtractedProduct.CURRENCY, upper(prop(scope, "priceCurrency")), s);
        Element av = scope.selectFirst("[itemprop=availability]");
        if (av != null) out.put(ExtractedProduct.AVAILABILITY, Availability.normalize(av.hasAttr("href") ? av.attr("href") : value(av)), s);
        List<String> imgs = new ArrayList<>();
        for (Element i : scope.select("[itemprop=image]")) imgs.add(i.hasAttr("src") ? i.absUrl("src") : i.hasAttr("content") ? i.attr("content") : i.absUrl("href"));
        out.put(ExtractedProduct.IMAGES, imgs.stream().filter(x -> !x.isBlank()).toList(), s);
    }

    private String prop(Element scope, String name) {
        Element e = scope.selectFirst("[itemprop=" + name + "]");
        return e == null ? null : value(e);
    }

    private String value(Element e) {
        String v = e.hasAttr("content") ? e.attr("content") : e.text();
        return v == null || v.isBlank() ? null : v.trim();
    }

    // ---- Open Graph / product: namespace -----------------------------------------------------------------------

    private void openGraph(Document doc, ExtractedProduct out) {
        Source s = Source.OPEN_GRAPH;
        out.put(ExtractedProduct.NAME, meta(doc, "og:title"), s);
        out.put(ExtractedProduct.DESCRIPTION, meta(doc, "og:description"), s);
        List<String> imgs = doc.select("meta[property=og:image], meta[property=og:image:url]").eachAttr("content").stream().filter(x -> !x.isBlank()).toList();
        out.put(ExtractedProduct.IMAGES, imgs, s);
        out.put(ExtractedProduct.BRAND, first(meta(doc, "product:brand"), meta(doc, "og:brand")), s);
        String amount = first(meta(doc, "product:price:amount"), meta(doc, "og:price:amount"), meta(doc, "product:sale_price:amount"));
        out.put(ExtractedProduct.PRICE, PriceParser.parse(amount), s);
        out.put(ExtractedProduct.CURRENCY, upper(first(meta(doc, "product:price:currency"), meta(doc, "og:price:currency"))), s);
        out.put(ExtractedProduct.AVAILABILITY, Availability.normalize(first(meta(doc, "product:availability"), meta(doc, "og:availability"))), s);
        out.put(ExtractedProduct.SKU, meta(doc, "product:retailer_item_id"), s);
        out.put(ExtractedProduct.GTIN, first(meta(doc, "product:ean"), meta(doc, "product:upc"), meta(doc, "product:gtin")), s);
        out.put(ExtractedProduct.CATEGORY, meta(doc, "product:category"), s);
        out.put(ExtractedProduct.CANONICAL_URL, meta(doc, "og:url"), s);
    }

    private String meta(Document doc, String property) {
        Element e = doc.selectFirst("meta[property=\"" + property + "\"], meta[name=\"" + property + "\"]");
        return e == null || e.attr("content").isBlank() ? null : e.attr("content").trim();
    }

    private String first(String... vals) {
        for (String v : vals) if (v != null && !v.isBlank()) return v;
        return null;
    }

    // ---- Plain HTML --------------------------------------------------------------------------------------------

    private void htmlMeta(Document doc, ExtractedProduct out, URI pageUri) {
        out.put(ExtractedProduct.DESCRIPTION, meta(doc, "description"), Source.HTML_META);
        out.put(ExtractedProduct.BRAND, first(meta(doc, "brand"), meta(doc, "product:brand")), Source.HTML_META);
        out.put(ExtractedProduct.SKU, doc.select("meta[itemprop=sku]").attr("content"), Source.HTML_META);
        org.jsoup.select.Elements h1 = doc.select("h1");
        if (h1.size() == 1 && !h1.first().text().isBlank()) out.put(ExtractedProduct.NAME, h1.first().text().trim(), Source.HTML_META);
        out.put(ExtractedProduct.NAME, doc.title(), Source.HTML_TITLE);
        Element canonical = doc.selectFirst("link[rel=canonical]");
        if (canonical != null) out.put(ExtractedProduct.CANONICAL_URL, canonical.absUrl("href"), Source.HTML_META);
    }
}
