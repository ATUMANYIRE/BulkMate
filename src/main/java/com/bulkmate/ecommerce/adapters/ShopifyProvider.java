package com.bulkmate.ecommerce.adapters;

import com.bulkmate.ecommerce.Availability;
import com.bulkmate.ecommerce.EcommerceProvider;
import com.bulkmate.ecommerce.ExtractedProduct;
import com.bulkmate.ecommerce.ExtractedProduct.Source;
import com.bulkmate.ecommerce.ExtractedProduct.Variant;
import com.bulkmate.ecommerce.PageContext;
import com.bulkmate.ecommerce.UrlNormalizer;
import com.bulkmate.ecommerce.fetch.FetchException;
import com.bulkmate.ecommerce.fetch.SafeHttpFetcher.Accept;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

/**
 * Shopify storefronts via the PUBLIC {@code /products/<handle>.js} endpoint (no credentials, no Admin API). If a store
 * disables it, robots.txt forbids it, or it errors, extraction falls back to the universal result with a warning.
 */
@Component
@RequiredArgsConstructor
public class ShopifyProvider implements EcommerceProvider {
    public static final String CODE = "SHOPIFY";
    private static final Pattern PRODUCT_PATH = Pattern.compile("^/(?:[a-z]{2}(?:-[a-z]{2,4})?/)?(?:collections/[^/]+/)?products/([^/?#]+)");
    private static final Pattern CURRENCY = Pattern.compile("Shopify\\.currency\\s*=\\s*\\{\\s*\"active\"\\s*:\\s*\"([A-Za-z]{3})\"");
    private final ObjectMapper json;

    @Override
    public String code() {
        return CODE;
    }

    @Override
    public double detect(PageContext ctx, List<String> reasons) {
        String html = ctx.html();
        double score = 0;
        if (html.contains("cdn.shopify.com")) { score += 0.5; reasons.add("assets served from cdn.shopify.com"); }
        if (html.contains("Shopify.shop") || html.contains("window.Shopify") || html.contains("Shopify.theme")) { score += 0.3; reasons.add("Shopify JavaScript object present"); }
        if (!ctx.doc().select("meta[name^=shopify-]").isEmpty()) { score += 0.2; reasons.add("shopify-* meta tags"); }
        if (score > 0 && PRODUCT_PATH.matcher(ctx.finalUri().getPath()).find()) { score += 0.2; reasons.add("URL path is /products/<handle>"); }
        return Math.min(score, 1);
    }

    @Override
    public void enrich(PageContext ctx, ExtractedProduct out) {
        Matcher m = PRODUCT_PATH.matcher(ctx.finalUri().getPath());
        if (!m.find()) {
            out.warn("Shopify store detected but the URL is not a /products/ page; used page metadata only");
            return;
        }
        String handle = m.group(1).replaceAll("\\.(js|json)$", "");
        JsonNode p;
        try {
            p = json.readTree(ctx.fetcher().get(ctx.origin() + "/products/" + handle + ".js", Accept.JSON).text());
        } catch (FetchException e) {
            out.warn("Shopify product endpoint unavailable (" + e.getCode() + "); used page metadata only");
            return;
        } catch (Exception e) {
            out.warn("Shopify product endpoint returned unreadable data; used page metadata only");
            return;
        }
        Source s = Source.PLATFORM_API;
        out.put(ExtractedProduct.NAME, text(p, "title"), s);
        out.put(ExtractedProduct.BRAND, text(p, "vendor"), s);
        out.put(ExtractedProduct.DESCRIPTION, p.hasNonNull("description") ? Jsoup.parse(p.get("description").asText()).text() : null, s);
        out.put(ExtractedProduct.CATEGORY, text(p, "type"), s);
        List<String> imgs = new ArrayList<>();
        if (p.has("images")) p.get("images").forEach(i -> imgs.add(i.asText().startsWith("//") ? "https:" + i.asText() : i.asText()));
        out.put(ExtractedProduct.IMAGES, imgs, s);
        if (p.has("tags") && p.get("tags").isArray() && !p.get("tags").isEmpty()) {
            List<String> tags = new ArrayList<>();
            p.get("tags").forEach(t -> tags.add(t.asText()));
            out.specifications().put("tags", String.join(", ", tags));
        }
        String currency = out.string(ExtractedProduct.CURRENCY);
        if (currency == null) {
            Matcher cm = CURRENCY.matcher(ctx.html());
            if (cm.find()) {
                currency = cm.group(1).toUpperCase();
                out.put(ExtractedProduct.CURRENCY, currency, Source.PLATFORM_PAGE_DATA);
            }
        }
        List<String> optionNames = new ArrayList<>();
        if (p.has("options")) p.get("options").forEach(o -> optionNames.add(o.isObject() ? o.path("name").asText() : o.asText()));
        String wantedVariant = UrlNormalizer.queryParam(ctx.requestedUri(), "variant");
        if (wantedVariant == null) wantedVariant = UrlNormalizer.queryParam(ctx.finalUri(), "variant");
        out.variants().clear();
        boolean assumed = false;
        for (JsonNode v : p.path("variants")) {
            Map<String, String> options = new LinkedHashMap<>();
            for (int i = 0; i < optionNames.size() && i < 3; i++) {
                String val = text(v, "option" + (i + 1));
                if (val != null && !val.equalsIgnoreCase("Default Title")) options.put(optionNames.get(i), val);
            }
            BigDecimal price = null;
            if (v.hasNonNull("price") && currency != null) {
                // The public .js endpoint reports prices in hundredths of the currency unit.
                price = new BigDecimal(v.get("price").asText()).movePointLeft(2);
                if (safeDigits(currency) != 2) assumed = true;
            }
            String title = text(v, "title");
            out.variants().add(new Variant(text(v, "id"), "Default Title".equalsIgnoreCase(title) ? null : title, text(v, "sku"), text(v, "barcode"), null,
                    price, currency, Availability.normalize(v.path("available").asText()), options, v.path("id").asText().equals(wantedVariant), s));
        }
        if (assumed) out.warn("Shopify price scale assumed to be 1/100 of the currency unit for a currency with a different minor unit");
        if (currency == null && p.path("variants").size() > 0) out.warn("Shopify prices were found but the store currency is unknown; prices discarded");
    }

    private int safeDigits(String currency) {
        try {
            return Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException e) {
            return 2;
        }
    }

    private String text(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() || !v.isValueNode() || v.asText().isBlank() ? null : v.asText().trim();
    }
}
