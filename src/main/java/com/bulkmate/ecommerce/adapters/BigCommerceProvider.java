package com.bulkmate.ecommerce.adapters;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.ecommerce.CredentialedProvider;
import com.bulkmate.ecommerce.ExtractedProduct;
import com.bulkmate.ecommerce.ExtractedProduct.Source;
import com.bulkmate.ecommerce.PageContext;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

/**
 * BigCommerce from PUBLIC page data (JSON-LD/Open Graph are handled universally; this adds SKU and currency from the
 * Stencil theme). The Catalog/Storefront APIs need an access token: the credential slot exists, no authenticated client is implemented.
 */
@Component
@RequiredArgsConstructor
public class BigCommerceProvider implements CredentialedProvider {
    public static final String CODE = "BIGCOMMERCE";
    private static final Pattern BC_CURRENCY = Pattern.compile("\"currency\"\\s*:\\s*\\{[^}]*\"code\"\\s*:\\s*\"([A-Za-z]{3})\"");
    private final BulkMateProperties props;

    @Override
    public String code() {
        return CODE;
    }

    @Override
    public String credentialKey() {
        return "bigcommerce";
    }

    @Override
    public double detect(PageContext ctx, List<String> reasons) {
        String html = ctx.html();
        double score = 0;
        if (html.contains("cdn11.bigcommerce.com") || html.contains("bigcommerce.com/s-")) { score += 0.6; reasons.add("assets served from BigCommerce CDN"); }
        if (html.contains("BCData") || html.contains("bigcommerce-")) { score += 0.4; reasons.add("BigCommerce Stencil objects"); }
        if (!ctx.doc().select("[data-product-id][data-product-sku], .productView").isEmpty()) { score += 0.2; reasons.add("Stencil product view"); }
        return Math.min(score, 1);
    }

    @Override
    public void enrich(PageContext ctx, ExtractedProduct out) {
        if (props.ecommerce().providers().getOrDefault(credentialKey(), new BulkMateProperties.ProviderCredentials(null, null, null, null)).configured()) {
            out.warn("BigCommerce credentials are configured but the authenticated API client is not implemented; public page data was used");
        }
        Element sku = ctx.doc().selectFirst("[data-product-sku], dd.productView-info-value--sku, [itemprop=sku]");
        if (sku != null) {
            String v = sku.hasAttr("data-product-sku") ? sku.attr("data-product-sku") : sku.hasAttr("content") ? sku.attr("content") : sku.text();
            out.put(ExtractedProduct.SKU, v, Source.PLATFORM_PAGE_DATA);
        }
        if (out.string(ExtractedProduct.CURRENCY) == null) {
            Matcher m = BC_CURRENCY.matcher(ctx.html());
            if (m.find()) out.put(ExtractedProduct.CURRENCY, m.group(1).toUpperCase(), Source.PLATFORM_PAGE_DATA);
        }
    }
}
