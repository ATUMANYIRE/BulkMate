package com.bulkmate.ecommerce.adapters;

import com.bulkmate.ecommerce.Availability;
import com.bulkmate.ecommerce.EcommerceProvider;
import com.bulkmate.ecommerce.ExtractedProduct;
import com.bulkmate.ecommerce.ExtractedProduct.Source;
import com.bulkmate.ecommerce.ExtractedProduct.Variant;
import com.bulkmate.ecommerce.PageContext;
import com.bulkmate.ecommerce.fetch.FetchException;
import com.bulkmate.ecommerce.fetch.SafeHttpFetcher.Accept;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

/** WooCommerce via the public Store API ({@code /wp-json/wc/store/v1/products}); no keys needed for published products. */
@Component
@RequiredArgsConstructor
public class WooCommerceProvider implements EcommerceProvider {
    public static final String CODE = "WOOCOMMERCE";
    private static final int MAX_VARIATION_LOOKUPS = 10;
    private final ObjectMapper json;

    @Override
    public String code() {
        return CODE;
    }

    @Override
    public double detect(PageContext ctx, List<String> reasons) {
        String html = ctx.html();
        double score = 0;
        if (ctx.doc().select("meta[name=generator][content*=WooCommerce]").size() > 0) { score += 0.6; reasons.add("generator meta is WooCommerce"); }
        if (html.contains("wp-content/plugins/woocommerce")) { score += 0.4; reasons.add("WooCommerce plugin assets"); }
        if (ctx.doc().body() != null && ctx.doc().body().hasClass("woocommerce")) { score += 0.3; reasons.add("body class 'woocommerce'"); }
        if (ctx.doc().body() != null && ctx.doc().body().className().contains("single-product")) { score += 0.2; reasons.add("single-product page"); }
        return Math.min(score, 1);
    }

    @Override
    public void enrich(PageContext ctx, ExtractedProduct out) {
        String path = ctx.finalUri().getPath();
        String[] segs = path.split("/");
        String slug = null;
        for (int i = segs.length - 1; i >= 0; i--) if (!segs[i].isBlank()) { slug = segs[i]; break; }
        if (slug == null) { out.warn("WooCommerce store detected but no product slug in the URL"); return; }
        JsonNode p;
        try {
            JsonNode arr = json.readTree(ctx.fetcher().get(ctx.origin() + "/wp-json/wc/store/v1/products?slug=" + URLEncoder.encode(slug, StandardCharsets.UTF_8), Accept.JSON).text());
            if (!arr.isArray() || arr.isEmpty()) { out.warn("WooCommerce Store API has no product for this slug; used page metadata only"); return; }
            p = arr.get(0);
        } catch (FetchException e) {
            out.warn("WooCommerce Store API unavailable (" + e.getCode() + "); used page metadata only");
            return;
        } catch (Exception e) {
            out.warn("WooCommerce Store API returned unreadable data; used page metadata only");
            return;
        }
        Source s = Source.PLATFORM_API;
        out.put(ExtractedProduct.NAME, Jsoup.parse(p.path("name").asText("")).text(), s);
        out.put(ExtractedProduct.SKU, text(p, "sku"), s);
        out.put(ExtractedProduct.GTIN, text(p, "global_unique_id"), s);
        String desc = text(p, "short_description") != null ? text(p, "short_description") : text(p, "description");
        out.put(ExtractedProduct.DESCRIPTION, desc == null ? null : Jsoup.parse(desc).text(), s);
        List<String> imgs = new ArrayList<>();
        p.path("images").forEach(i -> imgs.add(i.path("src").asText()));
        out.put(ExtractedProduct.IMAGES, imgs, s);
        if (p.path("categories").isArray() && !p.path("categories").isEmpty()) out.put(ExtractedProduct.CATEGORY, text(p.path("categories").get(0), "name"), s);
        JsonNode brands = p.path("brands");
        if (brands.isArray() && !brands.isEmpty()) out.put(ExtractedProduct.BRAND, text(brands.get(0), "name"), s);
        out.put(ExtractedProduct.AVAILABILITY, p.has("is_in_stock") ? (p.get("is_in_stock").asBoolean() ? "IN_STOCK" : "OUT_OF_STOCK") : null, s);

        JsonNode prices = p.path("prices");
        String currency = text(prices, "currency_code");
        int minor = prices.path("currency_minor_unit").asInt(2);
        out.put(ExtractedProduct.CURRENCY, currency, s);
        JsonNode variations = p.path("variations");
        if (variations.isArray() && !variations.isEmpty()) {
            out.variants().clear();
            int looked = 0;
            for (JsonNode v : variations) {
                Map<String, String> options = new LinkedHashMap<>();
                v.path("attributes").forEach(a -> options.put(a.path("name").asText(), a.path("value").asText()));
                BigDecimal price = null;
                String avail = null;
                if (looked++ < MAX_VARIATION_LOOKUPS) {
                    try {
                        JsonNode one = json.readTree(ctx.fetcher().get(ctx.origin() + "/wp-json/wc/store/v1/products/" + v.path("id").asLong(), Accept.JSON).text());
                        price = minorPrice(one.path("prices"), minor);
                        avail = one.has("is_in_stock") ? (one.get("is_in_stock").asBoolean() ? "IN_STOCK" : "OUT_OF_STOCK") : null;
                    } catch (Exception e) {
                        out.warn("Could not read the price of one variation");
                    }
                }
                out.variants().add(new Variant(v.path("id").asText(), null, null, null, null, price, currency, avail, options, false, s));
            }
            if (variations.size() > MAX_VARIATION_LOOKUPS) out.warn("Only the first " + MAX_VARIATION_LOOKUPS + " variation prices were fetched");
        } else {
            out.put(ExtractedProduct.PRICE, minorPrice(prices, minor), s);
        }
    }

    private BigDecimal minorPrice(JsonNode prices, int minor) {
        String v = text(prices, "price");
        return v == null ? null : new BigDecimal(v).movePointLeft(minor);
    }

    private String text(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() || !v.isValueNode() || v.asText().isBlank() ? null : v.asText().trim();
    }
}
