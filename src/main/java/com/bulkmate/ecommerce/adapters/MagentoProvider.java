package com.bulkmate.ecommerce.adapters;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.ecommerce.Availability;
import com.bulkmate.ecommerce.CredentialedProvider;
import com.bulkmate.ecommerce.ExtractedProduct;
import com.bulkmate.ecommerce.ExtractedProduct.Source;
import com.bulkmate.ecommerce.ExtractedProduct.Variant;
import com.bulkmate.ecommerce.PageContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

/**
 * Magento / Adobe Commerce from PUBLIC page data: structured data plus the configurable-product config Magento embeds in
 * {@code text/x-magento-init}. The authenticated REST catalog API requires an integration token: the credential slot
 * ({@code bulkmate.ecommerce.providers.magento.access-token}) exists but no authenticated client is implemented yet.
 */
@Component
@RequiredArgsConstructor
public class MagentoProvider implements CredentialedProvider {
    public static final String CODE = "MAGENTO";
    private final ObjectMapper json;
    private final BulkMateProperties props;

    @Override
    public String code() {
        return CODE;
    }

    @Override
    public String credentialKey() {
        return "magento";
    }

    @Override
    public double detect(PageContext ctx, List<String> reasons) {
        String html = ctx.html();
        double score = 0;
        if (!ctx.doc().select("script[type=text/x-magento-init]").isEmpty()) { score += 0.6; reasons.add("text/x-magento-init scripts"); }
        if (html.contains("Magento_") || html.contains("mage/cookies") || html.contains("Mage.Cookies")) { score += 0.4; reasons.add("Magento JavaScript modules"); }
        if (ctx.doc().body() != null && ctx.doc().body().className().contains("catalog-product-view")) { score += 0.3; reasons.add("catalog-product-view page"); }
        return Math.min(score, 1);
    }

    @Override
    public void enrich(PageContext ctx, ExtractedProduct out) {
        if (props.ecommerce().providers().getOrDefault(credentialKey(), new BulkMateProperties.ProviderCredentials(null, null, null, null)).configured()) {
            out.warn("Magento credentials are configured but the authenticated API client is not implemented; public page data was used");
        }
        for (Element s : ctx.doc().select("script[type=text/x-magento-init]")) {
            try {
                JsonNode cfg = findConfig(json.readTree(s.data()), 0);
                if (cfg != null) {
                    applyConfigurable(cfg, out);
                    return;
                }
            } catch (Exception ignored) {
                // an unreadable init block is not an error; try the next one
            }
        }
    }

    /** The swatch/configurable config is the object that has attributes + index + optionPrices. */
    private JsonNode findConfig(JsonNode n, int depth) {
        if (n == null || depth > 8) return null;
        if (n.isObject()) {
            if (n.has("attributes") && n.has("index") && n.has("optionPrices")) return n;
            for (JsonNode c : n) {
                JsonNode r = findConfig(c, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private void applyConfigurable(JsonNode cfg, ExtractedProduct out) {
        Map<String, String> attrLabels = new LinkedHashMap<>();
        Map<String, Map<String, String>> optionLabels = new LinkedHashMap<>();
        cfg.path("attributes").forEach(a -> {
            String id = a.path("id").asText();
            attrLabels.put(id, a.path("label").asText(a.path("code").asText(id)));
            Map<String, String> opts = new LinkedHashMap<>();
            a.path("options").forEach(o -> opts.put(o.path("id").asText(), o.path("label").asText()));
            optionLabels.put(id, opts);
        });
        String currency = out.string(ExtractedProduct.CURRENCY);
        out.variants().clear();
        cfg.path("index").fields().forEachRemaining(e -> {
            String productId = e.getKey();
            Map<String, String> options = new LinkedHashMap<>();
            e.getValue().fields().forEachRemaining(a -> options.put(attrLabels.getOrDefault(a.getKey(), a.getKey()),
                    optionLabels.getOrDefault(a.getKey(), Map.of()).getOrDefault(a.getValue().asText(), a.getValue().asText())));
            JsonNode priceNode = cfg.path("optionPrices").path(productId).path("finalPrice").path("amount");
            BigDecimal price = priceNode.isNumber() ? priceNode.decimalValue() : null;
            String sku = cfg.path("sku").path(productId).asText(null);
            out.variants().add(new Variant(productId, null, sku, null, null, price, currency, null, options, false, Source.PLATFORM_PAGE_DATA));
        });
        if (currency == null && !out.variants().isEmpty()) out.warn("Magento variant prices found but currency unknown; prices will be discarded");
    }

    @SuppressWarnings("unused")
    private static String avail(String s) {
        return Availability.normalize(s);
    }
}
