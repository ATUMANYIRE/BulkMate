package com.bulkmate.ecommerce.adapters;

import com.bulkmate.ecommerce.EcommerceProvider;
import com.bulkmate.ecommerce.ExtractedProduct;
import com.bulkmate.ecommerce.PageContext;
import java.util.List;
import org.springframework.stereotype.Component;

/** Fallback for any store: relies entirely on the universal extractor (structured data + metadata). Never claims to detect a platform. */
@Component
public class GenericProvider implements EcommerceProvider {
    public static final String CODE = "GENERIC";

    @Override
    public String code() {
        return CODE;
    }

    @Override
    public double detect(PageContext ctx, List<String> reasons) {
        return 0;
    }

    @Override
    public void enrich(PageContext ctx, ExtractedProduct product) {
        // nothing platform-specific: the universal extraction is the result
    }
}
