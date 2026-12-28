package com.bulkmate.ecommerce;

import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Chooses which platform adapter applies to a fetched page; falls back to the generic extractor. */
@Component
@RequiredArgsConstructor
public class StoreDetector {
    static final double MIN_SCORE = 0.5;
    private final ProviderRegistry registry;

    public record Detection(EcommerceProvider provider, double score, List<String> reasons) {}

    public Detection detect(PageContext ctx) {
        EcommerceProvider best = null;
        double bestScore = 0;
        List<String> bestReasons = List.of();
        for (EcommerceProvider p : registry.enabledSpecific()) {
            List<String> reasons = new ArrayList<>();
            double score = p.detect(ctx, reasons);
            if (score > bestScore) {
                best = p;
                bestScore = score;
                bestReasons = reasons;
            }
        }
        if (best == null || bestScore < MIN_SCORE) {
            return new Detection(registry.generic(), 0, List.of("no known e-commerce platform detected; using generic extraction"));
        }
        return new Detection(best, Math.round(bestScore * 100) / 100.0, bestReasons);
    }
}
